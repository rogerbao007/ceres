package com.ceres.ui.analysis

import com.ceres.data.Json
import com.ceres.data.units.FastDouble
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI


object LlmPolisher {

    /** 自定义端点的单次硬上限：8s 没回就当它没开，别拖住一次 1 分钟的分析。 */
    private const val TIMEOUT_MS = 8_000

    /** 内置免费模型的单次读超时：推理模型实测 8–17s 才出正文，给 18s。 */
    private const val FREE_READ_TIMEOUT_MS = 18_000

    /** 内置免费路由的总预算：一个超时后再多给一次的机会，超了就放弃（回退本地措辞）。 */
    private const val FREE_TOTAL_BUDGET_MS = 36_000L

    /**
     * 内置免费模型的输出额度。这些免 Key 路由里多数是 reasoning 模型：只给 400 会被思考耗尽，
     * 返回空正文 + finish_reason=length（2026-12-21 实测：openrouter/free 在 800 时空正文，
     * 2000 时 reasoning 716 tokens + 正文 33 tokens 正常返回）。1600 是实测够用的下限余量。
     */
    private const val FREE_MAX_TOKENS = 1_600

    /** 一次要润色的最大字符数：结论句一般 60–200 字，超过 2000 说明调用方传错了。 */
    private const val MAX_CHARS = 2_000

    /**
     * 「生成式简报」（发现页 AI 消息面分析，2026-12-21）的额度与时限：
     *  · 6000 tokens：实测免 Key 路由里多数是 reasoning 模型，思考就能吃掉 2500–5200 token。
     *    2026-12-21 10:39 复测：2600 时 nemotron-3.5-super-vl finish=length 只吐 33 字（思考用满 2600），
     *    给 9000 时同一 prompt 39s 正常 finish=stop 出 270 字（总用 2593）。6000 留出余量。
     *  · 单模型 60s / 总预算 140s：39s 才出稿的模型按 35s 会被读超时误杀（10:37 实测）；
     *    失败一支后还要留至少一支的机会。
     */
    private const val GENERATE_MAX_TOKENS = 6_000
    private const val GENERATE_READ_TIMEOUT_MS = 60_000
    private const val GENERATE_TOTAL_BUDGET_MS = 140_000L
    /** 报告字数的硬上限（prompt 要求 200–300 字；超了在句号/换行处截断，不切半个字）。 */
    private const val GENERATE_MAX_CHARS = 340
    private const val GENERATE_MIN_CHARS = 30

    private const val SYSTEM_PROMPT =
        "你是中文财经编辑。把用户给的结论改写得通顺、专业、紧凑，保持原意与立场。" +
            "硬性要求：1) 不得增加原文没有的数字、日期、价格、比例；" +
            "2) 不得新增原文没有的事实或建议；3) 不超过 120 个汉字；4) 只输出改写后的句子，不要解释。"

    /** 冷却时长全部由 [LlmRouter] 分类并持久化（429 阶梯 / Retry-After / 5xx→平台熔断 / bench），这里不再自带一套。 */


    data class Result(
        val ok: Boolean,
        val text: String,
        val error: String? = null,
        val model: String = "",
        val elapsedMs: Long = 0L,
        /** 实际出结果的模型键（`provider/modelId`）；下次生成时优先再找它，避免每次先撞一遍坏模型。 */
        val modelKey: String = "",
    )

    /** 内置路由遇到的 HTTP 非 2xx（带上状态码，便于区分 429/400 做冷却）。 */
    internal class HttpStatusException(
        val code: Int,
        val detail: String,
        /** 429 的 `Retry-After`（毫秒）；null = 响应没有这个头。路由按它决定冷却长度。 */
        val retryAfterMs: Long? = null,
    ) : Exception("HTTP $code${if (detail.isBlank()) "" else " · $detail"}")

    /** 探针用：替换内置路由的真实 HTTP。生产永远 null。 */
    internal var freeTransport: (suspend (FreeLlmCatalog.Model, String) -> String)? = null

    /** 探针用：清掉路由状态（冷却/统计/平台熔断/阶梯，连同落盘的那份）。 */
    internal fun resetCooldownsForTest() {
        LlmRouter.resetForTest()
    }

    /** 一次失败/成功翻译成路由的失败类别（分类表在 [LlmRouter.kindOf] 一处定义）。 */
    private fun kindOf(e: Exception): LlmRouter.Kind = when (e) {
        is HttpStatusException -> LlmRouter.kindOf(e.code)
        else -> LlmRouter.Kind.TIMEOUT
    }

    /** 全冷却时「不发请求、直接报秒数」。 */
    private fun allCoolingReason(models: List<FreeLlmCatalog.Model>): String {
        val sec = ((LlmRouter.earliestRetryMs(models) + 999) / 1000).coerceAtLeast(1)
        return "内置免费模型都在冷却中，最早 $sec 秒后可重试"
    }

    /** 把 [source] 润色成通顺中文（自定义端点）；[hint] 用来说明这句是什么（例如「组合经理结论」）。 */
    suspend fun polish(source: String, hint: String, config: LlmConfig): Result {
        val text = source.trim()
        if (text.isEmpty()) return Result(false, source, "没有需要润色的文字")
        if (text.length > MAX_CHARS) return Result(false, source, "结论过长（${text.length} 字），未发给大模型")

        val body = buildBody(config.model, hint, text, 400)
        val started = System.currentTimeMillis()
        val reply = try {
            withContext(Dispatchers.IO) { postRaw(config.endpoint, config.apiKey, body, TIMEOUT_MS) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result(false, source, "大模型请求失败：${e.message?.take(80) ?: e.javaClass.simpleName}")
        }
        val checked = validate(reply, text)
        return checked.copy(model = config.model, elapsedMs = System.currentTimeMillis() - started)
    }

    /**
     * 用内置免费模型润色（免 Key）。按 [FreeLlmCatalog.candidates] 的顺序尝试，遇到
     * HTTP 429 / 400 / 超时 / 空正文就换下一个；失败的模型记一段冷却时间，避免每次调用
     * 都先撞一遍同一个坏模型。结果同样过 [numbersOf] 校验（数字对不上就换下一个模型）。
     */
    suspend fun polishFree(source: String, hint: String): Result {
        val text = source.trim()
        if (text.isEmpty()) return Result(false, source, "没有需要润色的文字")
        if (text.length > MAX_CHARS) return Result(false, source, "结论过长（${text.length} 字），未发给大模型")

        val started = LlmRouter.clock()
        val deadline = started + FREE_TOTAL_BUDGET_MS
        val models = FreeLlmCatalog.candidates()
        if (models.isEmpty()) return Result(false, source, "内置免费模型目录为空", elapsedMs = 0)

        // 顺序：路由分数降序（成功率高的会反超静态分高的），并保证跨平台至少一次机会。
        val plan = LlmRouter.attemptPlan(models, null, started)
        if (plan.isEmpty()) {
            return Result(false, source, allCoolingReason(models), elapsedMs = 0)
        }

        val errors = ArrayList<String>()
        for (model in plan) {
            val now = LlmRouter.clock()
            if (now >= deadline) {
                errors += "超出总时限"
                break
            }
            val body = buildBody(model.modelId, hint, text, FREE_MAX_TOKENS)
            val attemptStart = LlmRouter.clock()
            val reply = try {
                callFreeModel(model, body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LlmRouter.record(
                    model,
                    LlmRouter.Attempt(
                        kind = kindOf(e),
                        elapsedMs = LlmRouter.clock() - attemptStart,
                        retryAfterMs = (e as? HttpStatusException)?.retryAfterMs,
                    ),
                )
                errors += "${model.label}：${e.message?.take(60) ?: e.javaClass.simpleName}"
                continue
            }
            val checked = validate(reply, text)
            if (checked.ok) {
                LlmRouter.record(
                    model,
                    LlmRouter.Attempt(
                        kind = LlmRouter.Kind.SUCCESS,
                        elapsedMs = LlmRouter.clock() - attemptStart,
                        replyChars = checked.text.length,
                    ),
                )
                return Result(
                    ok = true,
                    text = checked.text,
                    model = "${model.label}（${model.providerName}·免费）",
                    elapsedMs = LlmRouter.clock() - started,
                )
            }
            val why = checked.error ?: "未成功"
            errors += "${model.label}：$why"
            // 空正文/过短通常是这个模型今天把输出额度全花在 reasoning 上，记冷却换人；
            // 「引入原文没有的数字」是内容问题，不冷却（下次仍可试），只换下一个。
            LlmRouter.record(
                model,
                LlmRouter.Attempt(
                    kind = if (why.contains("空内容") || why.contains("过短")) LlmRouter.Kind.EMPTY_BODY
                    else LlmRouter.Kind.CONTENT_MISMATCH,
                    elapsedMs = LlmRouter.clock() - attemptStart,
                ),
            )
        }
        val detail = when {
            errors.isEmpty() -> allCoolingReason(models)
            else -> "内置免费模型都不可用：${errors.take(3).joinToString("；")}"
        }
        return Result(false, source, detail, elapsedMs = LlmRouter.clock() - started)
    }

    /**
     * 生成一段新文本（不是润色）：给系统约束 + 数据摘要，返回模型正文。
     *
     * 与润色共用同一套约束：只信「原文里能找到的数字」（这里原文 = system + user 的整段输入），
     * 多一个数字就整段丢弃换下一个模型；失败即回退（返回 ok=false + 一句人话原因，由调用方决定
     * 显示错误还是隐藏）。[preferModelKey] 是上次成功的模型键：把它排第一位。
     */
    suspend fun generate(
        systemPrompt: String,
        userPrompt: String,
        route: LlmRoute?,
        preferModelKey: String? = null,
        maxTokens: Int = GENERATE_MAX_TOKENS,
        readTimeoutMs: Int = GENERATE_READ_TIMEOUT_MS,
        totalBudgetMs: Long = GENERATE_TOTAL_BUDGET_MS,
        maxChars: Int = GENERATE_MAX_CHARS,
        /** 免费模型是否带 `reasoning_effort:"none"`（null = 不带，旧调用方语义不变）。 */
        reasoningOff: Boolean = false,
    ): Result {
        if (route == null) return Result(false, "", "大模型未启用（设置 → 大模型开关）")
        val source = systemPrompt + "\n" + userPrompt
        val started = System.currentTimeMillis()
        return when (route) {
            is LlmRoute.Custom -> {
                val cfg = route.config
                val body = buildChatBody(cfg.model, systemPrompt, userPrompt, maxTokens)
                val reply = try {
                    withContext(Dispatchers.IO) { postRaw(cfg.endpoint, cfg.apiKey, body, readTimeoutMs) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Result(
                        false, "",
                        "大模型请求失败：${e.message?.take(80) ?: e.javaClass.simpleName}",
                        model = cfg.model, elapsedMs = System.currentTimeMillis() - started,
                    )
                }
                val checked = validateGenerated(reply, source, maxChars)
                if (checked.ok) {
                    checked.copy(model = cfg.model, elapsedMs = System.currentTimeMillis() - started)
                } else {
                    Result(false, "", checked.error ?: "大模型未返回可用内容", model = cfg.model, elapsedMs = System.currentTimeMillis() - started)
                }
            }
            LlmRoute.Free -> generateFree(
                systemPrompt, userPrompt, preferModelKey, maxTokens, readTimeoutMs, totalBudgetMs, maxChars, started,
                reasoningOff,
            )
        }
    }

    private suspend fun generateFree(
        systemPrompt: String,
        userPrompt: String,
        preferModelKey: String?,
        maxTokens: Int,
        readTimeoutMs: Int,
        totalBudgetMs: Long,
        maxChars: Int,
        started: Long,
        reasoningOff: Boolean,
    ): Result {
        val deadline = started + totalBudgetMs
        val all = FreeLlmCatalog.candidates()
        if (all.isEmpty()) return Result(false, "", "内置免费模型目录为空", elapsedMs = 0)
        // 路由决定顺序：分数降序；preferModelKey（上次成功的模型）提到第一位；跨平台至少一次机会。
        val plan = LlmRouter.attemptPlan(all, preferModelKey, started)
        if (plan.isEmpty()) {
            return Result(false, "", allCoolingReason(all), elapsedMs = LlmRouter.clock() - started)
        }
        val source = systemPrompt + "\n" + userPrompt
        val errors = ArrayList<String>()
        for (model in plan) {
            val now = LlmRouter.clock()
            if (now >= deadline) {
                errors += "超出总时限"
                break
            }
            val attemptStart = LlmRouter.clock()
            val reply = try {
                if (reasoningOff) {
                    callFreeWithReasoningOff(model, systemPrompt, userPrompt, maxTokens, readTimeoutMs)
                } else {
                    callFreeModel(model, buildChatBody(model.modelId, systemPrompt, userPrompt, maxTokens), readTimeoutMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LlmRouter.record(
                    model,
                    LlmRouter.Attempt(
                        kind = kindOf(e),
                        elapsedMs = LlmRouter.clock() - attemptStart,
                        retryAfterMs = (e as? HttpStatusException)?.retryAfterMs,
                    ),
                )
                errors += "${model.label}：${e.message?.take(60) ?: e.javaClass.simpleName}"
                continue
            }
            val checked = validateGenerated(reply, source, maxChars)
            if (checked.ok) {
                LlmRouter.record(
                    model,
                    LlmRouter.Attempt(
                        kind = LlmRouter.Kind.SUCCESS,
                        elapsedMs = LlmRouter.clock() - attemptStart,
                        replyChars = checked.text.length,
                    ),
                )
                return Result(
                    ok = true,
                    text = checked.text,
                    model = "${model.label}（${model.providerName}·免费）",
                    elapsedMs = LlmRouter.clock() - started,
                    modelKey = model.key,
                )
            }
            val why = checked.error ?: "未成功"
            errors += "${model.label}：$why"
            LlmRouter.record(
                model,
                LlmRouter.Attempt(
                    kind = if (why.contains("空内容") || why.contains("过短")) LlmRouter.Kind.EMPTY_BODY
                    else LlmRouter.Kind.CONTENT_MISMATCH,
                    elapsedMs = LlmRouter.clock() - attemptStart,
                ),
            )
        }
        val detail = when {
            errors.isEmpty() -> allCoolingReason(all)
            else -> "内置免费模型都不可用：${errors.take(3).joinToString("；")}"
        }
        return Result(false, "", detail, elapsedMs = LlmRouter.clock() - started)
    }

    private suspend fun callFreeModel(model: FreeLlmCatalog.Model, body: String, readTimeoutMs: Int = FREE_READ_TIMEOUT_MS): String = withContext(Dispatchers.IO) {
        val override = freeTransport
        if (override != null) override(model, body) else postRaw(model.chatUrl, "", body, readTimeoutMs)
    }

    /** 抽出文本里的所有数字串（去掉千分位与百分号，保留小数），用于「不许新增数字」的校验。 */
    internal fun numbersOf(text: String): Set<String> =
        Regex("""\d[\d,]*(?:\.\d+)?""").findAll(text)
            .map { it.value.replace(",", "").trimEnd('.') }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun validate(reply: String, source: String): Result {
        if (reply.isBlank()) return Result(false, source, "大模型返回空内容，已用本地措辞")
        val cleaned = reply.trim().trim('"', '“', '”').replace(Regex("\\s+"), " ").trim()
        if (cleaned.length < 4) return Result(false, source, "大模型返回内容过短，已用本地措辞")

        // 制度性校验：回复里出现原文没有的数字 → 一律不信（宁可留规则措辞）。
        val invented = numbersOf(cleaned) - numbersOf(source)
        if (invented.isNotEmpty()) {
            return Result(false, source, "大模型引入了原文没有的数字（${invented.take(3).joinToString("、")}），已丢弃")
        }
        return Result(true, cleaned)
    }

    /**
     * 生成结果的校验（保留换行与分点，所以不复用润色那条「压成一行」的 [validate]）：
     *  ① 空/过短 → 拒绝；② 出现的数字必须都能在输入里找到（比较的是**数值**，0.00 与 0 视为同一个）；
     *  ③ 超过 [maxChars] 时在句末截断，不硬切半个词。
     */
    private fun validateGenerated(reply: String, source: String, maxChars: Int): Result {
        if (reply.isBlank()) return Result(false, "", "大模型返回空内容")
        val cleaned = reply.trim().trim('"', '“', '”')
            .replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        if (cleaned.length < GENERATE_MIN_CHARS) return Result(false, "", "大模型返回内容过短（${cleaned.length} 字）")
        val noMarks = cleaned.replace(Regex("(?m)^\\s*(?:\\d+[.、)）]\\s*|[-•·*]\\s*)"), "")
        val invented = numericValues(noMarks) - numericValues(source)
        if (invented.isNotEmpty()) {
            return Result(false, "", "大模型引入了数据中没有的数字（${invented.take(3).joinToString("、")}）")
        }
        return Result(true, trimAtSentence(cleaned, maxChars))
    }

    /** 数值归一化：去掉千分位，0.00 → 0，3.50 → 3.5。 */
    private fun numericValues(text: String): Set<String> =
        Regex("""\d[\d,]*(?:\.\d+)?""").findAll(text).mapNotNull { m ->
            val v = FastDouble.parse(m.value.replace(",", "").trimEnd('.')) ?: return@mapNotNull null
            if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
        }.toSet()

    /** 超出 [max] 时回退到最后一个句末标点（。！？\n），没有句末标点才硬截。 */
    internal fun trimAtSentence(text: String, max: Int): String {
        if (text.length <= max) return text
        val head = text.substring(0, max)
        val cut = head.indexOfLast { it == '。' || it == '！' || it == '？' || it == '\n' }
        return if (cut >= max / 2) head.substring(0, cut + 1).trim() else head.trimEnd() + "…"
    }

    private fun buildChatBody(
        model: String,
        system: String,
        user: String,
        maxTokens: Int,
        reasoningEffort: String? = null,
    ): String = buildString(512) {
        append("{\"model\":").append(quote(model)).append(',')
        // reasoning_effort 只对**免费模型**路径加（见 [reasoningEffortNote]）；不带时与旧请求体逐字节相同
        if (reasoningEffort != null) {
            append("\"reasoning_effort\":").append(quote(reasoningEffort)).append(',')
        }
        append("\"temperature\":0.3,\"max_tokens\":").append(maxTokens).append(',')
        append("\"messages\":[")
        append("{\"role\":\"system\",\"content\":").append(quote(system)).append("},")
        append("{\"role\":\"user\",\"content\":").append(quote(user)).append("}]}")
    }


    internal const val REASONING_OFF = "none"

    /**
     * 免费模型调用（含 reasoning_effort 的 400 回退）：
     * 先带 [REASONING_OFF] 发；若服务端 400（不认识该参数）→ **不记失败**，去掉参数重发一次。
     * 第二次仍失败才抛出（由调用方按 [kindOf] 记冷却）。
     */
    private suspend fun callFreeWithReasoningOff(
        model: FreeLlmCatalog.Model,
        system: String,
        user: String,
        maxTokens: Int,
        readTimeoutMs: Int,
    ): String {
        val bodyWith = buildChatBody(model.modelId, system, user, maxTokens, REASONING_OFF)
        try {
            return callFreeModel(model, bodyWith, readTimeoutMs)
        } catch (e: HttpStatusException) {
            if (e.code != 400) throw e
            // 400：可能是"不认识 reasoning_effort"，也可能是真参数错。去掉该字段重发一次（不惩罚冷却）
            return callFreeModel(model, buildChatBody(model.modelId, system, user, maxTokens, null), readTimeoutMs)
        }
    }

    private fun buildBody(model: String, hint: String, text: String, maxTokens: Int): String = buildString(512) {
        append("{\"model\":").append(quote(model)).append(',')
        append("\"temperature\":0.3,\"max_tokens\":").append(maxTokens).append(',')
        append("\"messages\":[")
        append("{\"role\":\"system\",\"content\":").append(quote(SYSTEM_PROMPT)).append("},")
        append("{\"role\":\"user\",\"content\":").append(quote("【$hint】\n$text")).append("}]}")
    }

    // ------------------------------------------------------------------ 冷却（全部在 LlmRouter）

    // ------------------------------------------------------------------ HTTP

    private fun postRaw(endpoint: String, apiKey: String, body: String, readTimeoutMs: Int): String {
        val conn = URI(endpoint).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 4_000
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            if (apiKey.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) }.getOrNull().orEmpty()
                    .replace(Regex("\\s+"), " ").trim()
                throw HttpStatusException(code, err.take(120), retryAfterMsOf(conn.getHeaderField("Retry-After")))
            }
            val raw = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return extractContent(raw)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 解析 429 的 `Retry-After`：HTTP 规范允许两种形态 —— 秒数（"120"）或 HTTP 日期（"Wed, 21 Oct 2015 07:28:00 GMT"）。
     * 拿不到/解析不了就返回 null（路由会走「无头部」的 60→120→240 阶梯）。
     */
    internal fun retryAfterMsOf(header: String?, nowMs: Long = System.currentTimeMillis()): Long? {
        val v = header?.trim().orEmpty()
        if (v.isEmpty()) return null
        v.toLongOrNull()?.let { sec -> return (sec * 1000L).coerceAtLeast(0L) }
        val parsed = runCatching {
            val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
            fmt.parse(v)?.time
        }.getOrNull() ?: return null
        return (parsed - nowMs).coerceAtLeast(0L)
    }

    /** 兼容 OpenAI `choices[0].message.content` 与少数网关的 `output_text` / `content` 平铺形态。 */
    private fun extractContent(raw: String): String {
        val root = Json.tryParse(raw) ?: return ""
        // 注意 `JsonValue.get(key)` 只认对象键，数组要先用 `list()` 取出来（`path("choices","0")` 拿不到）。
        val first = root.list("choices").firstOrNull()
        first?.path("message", "content")?.asStringOrNull()?.let { return it }
        first?.path("text")?.asStringOrNull()?.let { return it }
        root["output_text"]?.asStringOrNull()?.let { return it }
        root["content"]?.asStringOrNull()?.let { return it }
        return ""
    }

    /** 极简 JSON 字符串转义（只有我们要发的两类文本）。 */
    private fun quote(s: String): String = buildString(s.length + 8) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }
}
