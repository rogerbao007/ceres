package com.ceres.data

import com.ceres.data.gate.SourceGate
import com.ceres.data.gate.SourceRegistry
import com.ceres.data.gate.SourceScheduler
import com.ceres.data.gate.SourceScheduler.EndpointClass
import com.ceres.data.perf.DayPolicy


object SourceAdmin {

    /**
     * 预览种子：给来源仪表板/散点图造一组"看起来像真跑过"的调用记录。
     *
     * **为什么在数据层**：限速器计数（`SourceScheduler.report` / `recordWin`）是数据层的私有状态，
     * UI 直接改它会绕过节流语义（arch-check 有门拦）。预览需要"有数据可画"，就把种子留在这里，
     * 由调用方（预览入口）显式调用；真机路径永远不调它。
     *
     * 桶类别必须与 `clsOf()` 对齐（QUOTES→QUOTE、BARS→KLINE、TRENDS→TREND），打错桶读不出来。
     */
    fun seedDemo() {
        val clsQuote = com.ceres.data.gate.SourceScheduler.EndpointClass.QUOTE
        val clsKline = com.ceres.data.gate.SourceScheduler.EndpointClass.KLINE
        val clsTrend = com.ceres.data.gate.SourceScheduler.EndpointClass.TREND
        // (源 id, 桶, 成功, 失败, 其中算"赢"的次数, 数据集)
        val plan = listOf(
            listOf("tdx", clsQuote, 96, 2, 95, "QUOTES"),        // ~97%
            listOf("em-push2", clsQuote, 62, 30, 62, "QUOTES"),  // ~67%
            listOf("hithink", clsQuote, 40, 3, 38, "QUOTES"),    // ~88%
            listOf("tencent", clsQuote, 25, 15, 25, "QUOTES"),   // ~62%
            listOf("sina", clsQuote, 6, 14, 6, "QUOTES"),        // 30% 以下
            listOf("em-his", clsKline, 0, 9, 0, "BARS"),         // 全失败 → 0%
            listOf("hithink", clsKline, 12, 1, 11, "BARS"),      // ~85%
            listOf("tushare", clsKline, 5, 2, 4, "BARS"),        // ~57%
            listOf("ths-trends", clsTrend, 3, 5, 3, "TRENDS"),    // ~37%
        )
        for (row in plan) {
            val id = row[0] as String
            val cls = row[1] as com.ceres.data.gate.SourceScheduler.EndpointClass
            val ok = row[2] as Int
            val fail = row[3] as Int
            val wins = row[4] as Int
            val dataset = row[5] as String
            val spec = com.ceres.data.gate.SourceRegistry.byId(id) ?: continue
            repeat(ok) { com.ceres.data.gate.SourceScheduler.report(spec, cls, ok = true, ms = 120) }
            repeat(fail) {
                com.ceres.data.gate.SourceScheduler.report(spec, cls, ok = false, ms = 700, detail = "预览种子")
            }
            repeat(wins) { com.ceres.data.gate.SourceScheduler.recordWin(id, dataset) }
        }
    }

    /** 一条腿。 */
    data class LegInfo(
        /** 源 id，与 `SourceRegistry` 同名（`tdx`/`hithink`/`em-push2`/`sina`…）。 */
        val id: String,
        /** 源的中文名（`通达信`/`同花顺`/`东财行情`…），UI 不再维护映射。 */
        val label: String,
        /** 桶键：`源:类别`（如 `sina:list`）；与 [SourceScheduler.bucketStats] 的键一致。 */
        val bucket: String,
        /** 现在能不能发：未停用 && 未冷却 && 还有配额。 */
        val usable: Boolean,
        /** 不能发的中文原因（能发时为 null）。 */
        val usableReason: String?,
        /** 今日成功率；`-1.0` = 无样本。 */
        val successRate: Double,
        val samples: Int,
        /** 平均延迟（毫秒）；0 = 无样本。 */
        val avgMs: Long,
        /** 剩余冷却毫秒（0 = 不在冷却）。 */
        val cooldownMs: Long,
        /** 最近一次被拒发的中文原因（从没被拒过为 null）。 */
        val rejectReason: String?,
        /** 被闸门拒发次数（没发出请求）；`samples` 里不含它。 */
        val refused: Int = 0,
        /**
         * 这条腿**真正发出去的请求数**（= 桶里 `totalOk + totalFail`，累计）。
         *
         * 与 [samples] 的区别：[samples] 是同一口径但读的是"当前配额窗口"，本字段是别的名字只为
         * 让散点图的横轴口径显式（散点图要"历史上一共打了多少次"）。
         */
        val requests: Int = 0,
        /** 这条腿在**这个数据集**上成为最终返回值的次数（同一批并发只有一个赢家）。 */
        val wins: Int = 0,

        val hedged: Int = 0,
        /**
         * `wins / (requests - hedged)`；**分母 ≤ 0 给 -1**（不给 0——那会把"从没被调用"读成"全失败"）。
         *
         * 分母扣掉 [hedged] 是 2026-11-30 的口径修正：被同批更强的腿顶掉不是"没命中"。
         */
        val hitRate: Double = -1.0,
        /** 层：枚举名 `KEY`/`PRIMARY`/`BACKUP`；`origin == "code"` 的腿给空串。 */
        val tier: String = "",

        val transport: String = "",

        val origin: String = "gate",
        /**
         * 这条腿的**能力差异**（不是故障）：目前只有 TDX 行情腿用得上。
         *
         * TDX 协议里没有行情时间戳（实测第 6 个 varint 是序列号不是秒），所以它回的
         * `Quote.quoteAt` 恒为 0。这不是"取不到"，而是"这个源不提供这一类字段"——
         * 写成注释让人去猜，UI 就会把 0 当"1970 年"显示。
         */
        val note: String = "",
        /**
         * 机器可读的不可用原因码（G-06/G-07 统一口径）：
         * `OK` / `COOLDOWN` / `REFUSED` / `NO_KEY` / `UNWIRED` / `NO_CLIENT`。
         * UI 目前只读 `usable`/`usableReason`；此字段为兼容新增（默认值在末尾）。
         */
        val reasonCode: String = "OK",
        /** 腿类型：`CODE`（绕闸门代码腿）/ `KEY`（Key 腿）/ `HTTP`（闸门或计划外 HTTP）/ `UNWIRED`。 */
        val kind: String = "HTTP",

        val keyRequired: Boolean = false,
    )

    /** 一个数据集的所有腿，按 [DayPolicy] 计划里的顺序（0 = 首腿）。 */
    data class DatasetLegs(
        val dataset: String,
        val datasetLabel: String,
        val legs: List<LegInfo>,
        /** 这份腿表属于哪个市场（`CN`/`HK`/`US`/`FUT`）。UI 直接显示，避免"以为在看 A 股其实是港股"。 */
        val market: String = com.ceres.data.MarketMode.CN.tag,
    )

    /**
     * 数据集 → 端点类别。
     *
     * 这张表是"数据集"与"服务端限流规则"的桥：同一个源在不同数据集下走的是不同端点，
     * 冷却也必须分开记（榜单被限速不该影响行情）。
     */
    private fun clsOf(dataset: DayPolicy.Dataset): EndpointClass = when (dataset.name) {
        // 用**字符串**匹配而不是枚举常量：`DayPolicy.Dataset` 还在长（tdx/perf 会加
        // INDICES/BREADTH/CONSTITUENTS），写枚举常量会让本文件在他们加之前就编不过。
        // 新增数据集如果没在这里登记，会落到 OTHER（按源整体算），不会静默算错类别。
        "QUOTES", "INDICES", "GLOBAL" -> EndpointClass.QUOTE
        "BARS" -> EndpointClass.KLINE
        "TRENDS" -> EndpointClass.TREND
        // 榜单与涨跌家数在服务端是同一族（新浪 getHQNodeData / TDX 排序榜），冷却共用一桶是对的。
        "RANK", "BREADTH" -> EndpointClass.RANK
        // 板块走新浪 newSinaHy/newFLJK（BOARD），成分股走 getHQNodeData/东财 clist（LIST）——
        // 两者在服务端是不同端点，桶也必须分开，否则板块被限速会连带成分股变"未测"。
        "BOARDS" -> EndpointClass.BOARD
        "CONSTITUENTS" -> EndpointClass.LIST
        "NEWS" -> EndpointClass.NEWS
        // 转债列表走 datacenter-web 的 RPT_BOND_CB_LIST（报表类，端点族与榜单不同桶）；
        // 基金走自有客户端不经过闸门，落 OTHER 即可（桶只用于展示"哪条腿在拖后腿"）。
        "BOND", "FUND" -> EndpointClass.OTHER
        else -> EndpointClass.OTHER
    }

    /**
     * 腿表：按数据集分组，组内顺序 = `DayPolicy` 计划里的轮转顺序（健康优先）。
     *
     * 只读、无网络、无锁等待（`bucketStats` 里只做一次同步读），可以在任意线程调用；
     * 但它不是"实时"的——数据随最近一次请求更新，所以 UI 别拿它当心跳。
     */
    /**
     * 当前市场（`SwitchableRepository` 在构造时绑进来）。
     *
     * 为什么要有这个注入：腿表是"当前这个市场能用的源"，而 `SourceAdmin` 是被 UI 直接调的
     * 单例，拿不到市场参数。默认 CN 是为了让没接线的地方（老探针）继续能跑。
     */
    @Volatile
    private var marketProvider: () -> com.ceres.data.MarketMode = { com.ceres.data.MarketMode.CN }

    fun bindMarket(provider: () -> com.ceres.data.MarketMode) {
        marketProvider = provider
    }

    fun legs(): List<DatasetLegs> = legs(marketProvider())

    /**
     * 腿表（按市场）。
     *
     * 以前是 `state.plans[ds]`（全局一张表），拆市场后必须显式给市场——
     * 否则港股页看到的"首选 通达信"其实是 A 股的计划，切过去必然先失败一次。
     */
    /**
     * 按**指定市场**出腿表（`internal`：体检/预取/跨市场诊断用）。
     *
     * 对外只有一个入口 [legs]（取当前市场）——以前两个 public 入口并存，设置页用了固定传 CN 那一版，
     * 结果切到港股后腿表还是 A 股的数字（lead 裁决 6）。
     */
    internal fun legs(market: com.ceres.data.MarketMode): List<DatasetLegs> {
        val state = DayPolicy.current()
        val out = ArrayList<DatasetLegs>(DayPolicy.Dataset.entries.size)
        for (ds in DayPolicy.Dataset.entries) {
            // 计划为空 ≠ 这个数据集没有腿：`FUND` 故意没有候选表（自有客户端不经闸门），
            // 它的三条腿只按「计划外」登记。旧写法 `?: continue` 会让整个基金页签消失

            val order = state.plan(ds, market)?.rotation ?: emptyList()
            val overflow = LegRegistry.overflowLegs(ds.name, market)
            if (order.isEmpty() && overflow.isEmpty()) continue
            val cls = clsOf(ds)
            val legs = ArrayList<LegInfo>(order.size + overflow.size)
            order.forEachIndexed { idx, id ->
                val base = legOf(id, cls, idx, ds.name, market.tag)
                val meta = LegRegistry.metaOf(ds.name, id)
                legs.add(
                    if (meta != null && base.note.isBlank() && meta.note.isNotBlank()) {
                        base.copy(note = meta.note, kind = meta.kind.name, keyRequired = meta.keyRequired)
                    } else base
                )
            }
            // 代码腿排在闸门腿之后（它们不占首腿的位置感），但**统计照常读**。
            //
            // 以前这里把 `samples`/`requests` 写死成 0、`successRate` 写死成 -1，于是同花顺
            // （BOARDS/RANK 的代码腿）和通达信排序榜在腿表上永远是「未使用」—— 哪怕它们每分钟

            // 不是没人记账，是**记账了界面也不读**。现在统一走 `legOf`（读 `(源, 数据集)` 累计桶），
            // 只把"这条腿在链路里的身份"用 copy 覆盖回去。
            // 代码腿 / Key 腿 / 计划外腿 / UNWIRED：全部来自 `LegRegistry`（唯一元数据），
            // 按声明顺序排在闸门腿之后；统计照常读 `legOf`（读 `(源, 数据集)` 累计桶）。
            var idx = order.size
            for (m in overflow) {
                val base = legOf(m.source, cls, idx, ds.name, market.tag)
                legs.add(overflowLegInfo(m, base))
                idx++
            }
            out.add(
                DatasetLegs(
                    dataset = ds.name, datasetLabel = ds.label, legs = legs, market = market.tag,
                )
            )
        }
        return out
    }

    /**
     * 把 [LegRegistry.LegSpec] 的元数据叠到 [legOf] 算出的闸门统计上。
     *
     * 兼容旧 `CodeLeg` 语义：代码腿 `origin="code"`、`bucket="${id}:code"`；计划外腿 `origin="offplan"`；
     * Key 腿/未接线腿也归到 `"code"`/`"offplan"`（UI 只认这三个 origin 字面量，不新增值以免 UI 文案错位）。
     * 可用性：Key 缺失一律 `NO_KEY` + `KeyStore.usableReason` 文案（与设置页同源）。
     */
    private fun overflowLegInfo(m: LegRegistry.LegSpec, base: LegInfo): LegInfo {
        val spec = SourceRegistry.byId(m.source)
        val needsKey = m.keyRequired || spec?.needsKey == true
        val keyMissing = if (needsKey) {
            runCatching { com.ceres.data.keys.KeyStore.usableReason(m.source) }.getOrNull()
        } else null
        val label = m.label ?: base.label
        return when (m.kind) {
            LegRegistry.Kind.CODE -> base.copy(
                label = label,
                bucket = "${m.source}:code",
                usable = base.usable && (m.usable ?: true) && keyMissing == null,
                usableReason = base.usableReason ?: keyMissing ?: m.usableReason,
                reasonCode = if (keyMissing != null) "NO_KEY" else base.reasonCode,
                origin = "code",
                note = m.note.ifBlank { base.note },
                kind = "CODE",
                keyRequired = needsKey,
            )
            LegRegistry.Kind.KEY -> base.copy(
                label = label,
                usable = base.usable && keyMissing == null,
                usableReason = base.usableReason ?: keyMissing ?: m.usableReason,
                reasonCode = when {
                    keyMissing != null -> "NO_KEY"
                    base.reasonCode == "OK" -> "OK"
                    else -> base.reasonCode
                },
                origin = "code",
                note = m.note.ifBlank { base.note },
                kind = "KEY",
                keyRequired = true,
            )
            LegRegistry.Kind.HTTP -> base.copy(
                label = label,
                usable = base.usable && (m.usable ?: true) && keyMissing == null,
                usableReason = base.usableReason ?: keyMissing ?: m.usableReason,
                reasonCode = if (keyMissing != null) "NO_KEY" else base.reasonCode,
                origin = "offplan",
                note = m.note.ifBlank { base.note },
                kind = "HTTP",
                keyRequired = needsKey,
            )
            LegRegistry.Kind.UNWIRED -> {
                val noClient = m.unwiredReason.contains("无客户端")
                base.copy(
                    label = label,
                    usable = false,
                    usableReason = m.unwiredReason.ifBlank { "未接线（无客户端代码）" },
                    reasonCode = if (noClient) "NO_CLIENT" else "UNWIRED",
                    origin = "offplan",
                    note = m.note.ifBlank { m.unwiredReason },
                    kind = "UNWIRED",
                    keyRequired = false,
                )
            }
        }
    }

    /** 代码腿（来源：`LegRegistry`，不再手写在 SourceAdmin 里）。 */
    private fun codeLegsOf(dataset: String, market: com.ceres.data.MarketMode): List<LegRegistry.LegSpec> =
        LegRegistry.codeLegs(dataset, market)

    /** 计划外腿（来源：`LegRegistry`）。 */
    private fun offPlanLegsOf(dataset: String, market: com.ceres.data.MarketMode): List<LegRegistry.LegSpec> =
        LegRegistry.offPlanLegs(dataset, market)

    private fun legOf(
        sourceId: String,
        cls: EndpointClass,
        order: Int,
        dataset: String,
        marketOfLegs: String? = null,
    ): LegInfo {
        val spec = SourceRegistry.byId(sourceId)
            ?: return LegInfo(
                id = sourceId, label = sourceId,
                bucket = if (cls == EndpointClass.OTHER) sourceId else "$sourceId:${cls.key}",
                usable = false, usableReason = "该源未在 SourceRegistry 登记",
                successRate = -1.0, samples = 0, avgMs = 0L, cooldownMs = 0L, rejectReason = null, refused = 0,
                reasonCode = "REFUSED",
            )

        // 拿不到才回落 (源, 类别)：那说明这条腿在这个数据集上确实还没被请求过。
        // 令牌/冷却仍然只有类别级的（配额按类别算，这份统计不参与限速）。
        val stCls = SourceScheduler.bucketStats(spec, cls)
        // 展示桶按**当前展示的市场**取（设置页腿表是按市场列出的一列）：腿表算的是
        // "这个市场的腿表现得怎样"，A 股 tencent 的数字不能被读进港美那一行。
        val mk = marketOfLegs
        val st = SourceScheduler.datasetBucketStats(spec, dataset, mk) ?: stCls
        val manualDisabled = SourceGate.isDisabled(spec.id)
        // 临时停用（源侧 429/封禁后的冷却窗口）：run() 会在发出前跳过它，腿表若仍显示"可用"就是骗人。

        val tempDisabledMs = runCatching { SourceGate.tempDisableRemainingMs(spec.id) }.getOrDefault(0L)
        val disabled = manualDisabled || tempDisabledMs > 0L
        val quotaOut = stCls.quotaLeft <= 0


        val refusedRecently = st.lastRejectAtMs > 0L &&
            System.currentTimeMillis() - st.lastRejectAtMs < 60_000L
        // 东财 push2 一族熔断打开时，请求在碰闸门之前就返回了，桶里没有 fail/refused，
        // 只看桶会误报"可用"。这里把熔断状态并进来（只对东财系 spec 有意义）。
        // 只对 push2 一族有意义：熔断是 `emGet()`（ulist/clist/kline/trends）在跳的，
        // datacenter / np-listapi 走的是 `Em.httpGet` 另一条路，不该跟着显示熔断。
        val circuitOpen = (spec.id == "em-push2" || spec.id == "em-his") &&
            runCatching { com.ceres.data.eastmoney.Em.circuitOpen() }.getOrDefault(false)
        // 需要 Key 的源：没 Key 时**一条请求都不该发**（发了只会 401，还弄脏健康分/冷却），
        // 而且"没 Key"绝不能显示成"源挂了"——文案统一走 KeyStore（与设置页同源）。
        val keyMissing = if (spec.needsKey) {
            runCatching { com.ceres.data.keys.KeyStore.usableReason(spec.id) }.getOrNull()
        } else null
        // 可用性一律看**类别桶**（冷却/配额/被拒都在那一层；数据集桶没有令牌概念）
        val usable = !disabled && stCls.cooldownMs <= 0L && !quotaOut && !refusedRecently && !circuitOpen &&
            keyMissing == null
        val cdMs = stCls.cooldownMs
        val reason = when {
            keyMissing != null -> keyMissing
            manualDisabled -> "${spec.label} 已被你手动停用"
            tempDisabledMs > 0L -> "${spec.label} 临时停用（${(tempDisabledMs + 999) / 1000}s 后自动恢复）"
            cdMs > 0L -> "${spec.label} 冷却中 ${(cdMs + 999) / 1000}s"
            quotaOut -> "${spec.label} 本轮配额已用尽"
            circuitOpen -> "${spec.label} 熔断中（连续断连，30 秒后自动重试）"
            refusedRecently -> st.lastReject ?: "${spec.label} 刚被闸门拒发"
            else -> null
        }
        val reasonCode = when {
            keyMissing != null -> "NO_KEY"
            manualDisabled || tempDisabledMs > 0L -> "REFUSED"
            cdMs > 0L -> "COOLDOWN"
            quotaOut || circuitOpen || refusedRecently -> "REFUSED"
            else -> "OK"
        }
        // 统计一律读**累计**值：`st.ok/st.fail` 是当前配额窗口的计数，每 60 秒被 refill() 清零，
        // 用它算 samples 会把明明在用的源显示成「未测」（而 avgMs 取自累计，于是出现
        // 「未测 · 90ms」这种自相矛盾的读数）。
        val n = st.totalOk + st.totalFail
        val okCount = st.totalOk
        // 分子/分母/"该赢没赢"必须是**同一个作用域** `(源, 数据集, 市场)`。
        //
        // R11-B-03：以前这里 `hedged = hedgedOf(spec.id, dataset)`（不带市场）——`hedgedOf` 在
        // market==null 时按前缀 `src|dataset` 合计，于是 A 股 tencent 的分母里混进了港美这一份
        // "该赢没赢"，命中率被系统性拉低（而分子 `winsOf(..., mk)` 是带市场的：两边不同源）。
        // 现在与 `hitRate` 共用同一对 val，只有一处口径。
        val wins = SourceScheduler.winsOf(spec.id, dataset, mk)
        val hedged = if (n == 0) 0 else SourceScheduler.hedgedOf(spec.id, dataset, mk)
        // 能力差异（协议不提供）与故障要分开表达：TDX 的行情没有时间戳字段，不是它坏了
        val note = if (spec.id == TDX_QUOTE_SOURCE && cls == EndpointClass.QUOTE) TDX_NO_TIMESTAMP_NOTE else ""
        return LegInfo(
            id = spec.id,
            label = spec.label,
            bucket = if (cls == EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}",
            usable = usable,
            usableReason = reason,
            successRate = if (n == 0) -1.0 else okCount.toDouble() / n,
            samples = n,
            avgMs = st.avgMs,
            cooldownMs = cdMs,
            rejectReason = st.lastReject,
            refused = st.refused,
            requests = n.toInt(),
            wins = wins,
            hedged = hedged,
            // 分母扣掉"该赢没赢"；分母 ≤0 → -1（与 successRate 同一条纪律）
            hitRate = run {
                val w = wins
                val h = hedged
                // 分母口径：**请求数 − 该赢没赢**（被同批更强的腿顶掉不算没命中）。
                //
                // 但"分母 ≤ 0"不能一律读成"未使用"：`n = 0` 才是真没有样本（→ -1）；
                // `n > 0 且 h == n` 是"发了 N 次、一次都没赢"—— 那是 **0%**，不是"没被调用"。
                // 第一版把这两种混在一起（都走 `den <= 0 → -1`），于是「51 次 · 0%」在界面上

                when {
                    n <= 0 -> -1.0
                    n - h <= 0 -> 0.0
                    else -> (w.toDouble() / (n - h)).coerceIn(0.0, 1.0)
                }
            },
            tier = spec.tier.name,
            transport = spec.transport,
            note = note,
            reasonCode = reasonCode,
            kind = if (spec.needsKey) "KEY" else "HTTP",
            keyRequired = spec.needsKey,
        )
    }

    /** TDX 在报价桶里的 id。 */
    private const val TDX_QUOTE_SOURCE = "tdx"

    /**
     * TDX 行情腿的说明：**协议不提供时间戳**，所以 `quoteAt` 恒为 0。
     *
     * UI 的口径（与 lead 2026-11-25 裁定一致）：`quoteAt == 0` 时显示「实时 · 3 秒」这类
     * **延迟量级**，不显示"更新于几点几分"——没有时间就不要编一个。
     */
    const val TDX_NO_TIMESTAMP_NOTE: String = "无时间戳（通达信协议不提供）：quoteAt 恒为 0，界面按「实时·秒级」展示，不显示更新时间"


    fun summaryLine(limit: Int = 3): String {
        val all = legs()
        if (all.isEmpty()) return "数据源未就绪"
        val picked = all.take(limit)
        return picked.joinToString(" · ") { d ->
            val usable = d.legs.count { it.usable }
            "${d.datasetLabel} $usable/${d.legs.size} 腿可用"
        }
    }

    /** 设置页顶部一行：「20 个源 · 3 条被停用 · 2 条冷却中」。 */
    fun overviewLine(): String {
        val specs = SourceRegistry.ALL
        val disabled = specs.count { SourceGate.isDisabled(it.id) }
        val cooling = specs.count { SourceScheduler.cooldownRemainingMs(it) > 0L }
        return buildString {
            append(specs.size).append(" 个源")
            if (disabled > 0) append(" · ").append(disabled).append(" 条被停用")
            if (cooling > 0) append(" · ").append(cooling).append(" 条冷却中")
        }
    }


    fun install(disabledCsv: () -> String, enabledCsv: () -> String) {
        SourceGate.bind {
            val factoryOff = SourceRegistry.DEFAULT_DISABLED
            val userOn = SourceGate.parseCsv(enabledCsv())
            val userOff = SourceGate.parseCsv(disabledCsv())
            (factoryOff - userOn) + userOff
        }
    }

    // ────────────────────────────────────────────────────────────────

    // ────────────────────────────────────────────────────────────────

    /**
     * 一条源的对外描述。**`successRate = -1.0` 表示"今日没有样本"**，不是 0%：
     * 界面写"今日 0%"和"今日 —"是两件事，前者是在编数据。
     */
    data class SourceInfo(
        val id: String,
        val label: String,
        /** 出厂默认关闭（`SourceRegistry.DEFAULT_DISABLED`）。 */
        val defaultOff: Boolean,
        /** 现在是否可用 = !(有效停用集包含它)。 */
        val enabled: Boolean,

        val notWired: Boolean,
        val successRate: Double,
        val samples: Int,
        val avgMs: Long,
        val cooldownMs: Long,
        val note: String = "",

        val requests: Int = 0,
        /** 这条腿成为**最终返回值**的次数（同一批并发只有一个赢家）。分母为 0 时 hitRate = -1。 */
        val wins: Int = 0,
        /** `wins / requests`；**分母 0 给 -1**（不给 0 —— 那会把"从没被调用"读成"全失败"）。 */
        val hitRate: Double = -1.0,
        /**
         * 层：**枚举名** `KEY` / `PRIMARY` / `BACKUP`（读 `SourceSpec.tier`）。
         *
         * 为什么不给人话「T1 主力」：文案归 UI（`ScatterTier` 已经有自己的中文字面），
         * 数据层给人话就等于把两层文案各存一份，早晚漂。空串 = 该腿不在 `SourceRegistry`（无层可言）。
         */
        val tier: String = "",
        /** 被自家闸门拒发的次数（与 [requests] 严格分离，散点图里用灰点表示）。 */
        val refused: Int = 0,
        /** 传输方式：`"tcp"` / `"http"` / `"key"`；空串 = 未知（读 `SourceSpec.transport`，UI 不许按 id 猜）。 */
        val transport: String = "",
    )

    /** 还没接线的源：有 spec、能被列出，但任何数据集都不用它（由 `LegRegistry` 生成，不再手写）。 */
    private val NOT_WIRED: Set<String> = LegRegistry.NOT_WIRED


    object GateSourceAdmin {


        @Volatile
        private var overrideDisabled: String? = null

        @Volatile
        private var overrideEnabled: String? = null


        fun applyUserDisabled(disabledCsv: String, enabledCsv: String) {
            overrideDisabled = disabledCsv
            overrideEnabled = enabledCsv
            SourceGate.bind { effectiveDisabled() }
            SourceGate.invalidate()
        }

        /** 当前有效停用集。有 [applyUserDisabled] 注入时按覆盖公式算，否则直读 [SourceGate]。 */
        fun effectiveDisabled(): Set<String> {
            val off = overrideDisabled
            val on = overrideEnabled
            if (off == null && on == null) return SourceGate.disabled()
            return (SourceGate.parseCsv(off) + SourceRegistry.DEFAULT_DISABLED) - SourceGate.parseCsv(on)
        }

        /** 源的中文名（设置页/我的页都要，避免 UI 再维护一份映射）。 */
        fun labelOf(id: String): String = SourceRegistry.byId(id)?.label ?: id

        /**
         * 源级清单。参数可显式传入（探针要验"停用某个源不影响别的源"），
         * 不传就用当前注入的偏好。
         */
        fun snapshot(
            disabled: Set<String>? = null,
            enabled: Set<String>? = null,
        ): List<SourceInfo> {
            // 显式传参只给探针用（验"停用 A 不影响 B"）；生产路径一律走 SourceGate 的真实注入。
            val off = if (disabled == null) SourceGate.disabled()
            else (disabled + SourceRegistry.DEFAULT_DISABLED) - (enabled ?: emptySet())
            return SourceRegistry.ALL.map { spec ->
                // **按源合计所有类别桶**，不是只看 OTHER（2026-11-30 修）：
                // `Em.httpGet` 会把资讯归到 `NEWS`、K 线归到 `KLINE`，只读 OTHER 的话
                // 这些源在"源级摘要"里永远是 0 请求——而它们明明在跑。
                // 以前这里是 `st = bucketStats(spec, EndpointClass.OTHER)` —— 单个类别桶 + 当前市场，
                // 而分母 `n = agg.ok+agg.fail` 是**全类别跨市场**：分子来自 A、分母来自 B，成功率
                // 既不是 A 的也不是 B 的（R11-B-04）。现在全部读 agg（同一批数字），
                // 且 agg 自带的 avgMs/refused 也换成它，避免"请求数看全量、延迟看单桶"。
                // 需要单桶的只有 `cooldownMs`（那是源级冷却，不是统计）。
                // 源级摘要**跨市场合计**：它是"这条源在整机上的表现"，不是某市场的腿。
                // 腿表里的按市场数字在 `legOf` 里（那里显式传 market.tag）。
                // 跨市场合计传**空串**（=该源所有"无市场维的共享桶"）：报价类的数据集桶
                // （`src:QUOTE:数据集:市场`）会**反向镜像**一份到共享桶 `src:QUOTE`，所以读空串
                // 恰好是"每请求一份"；而传 `null` 会把数据集桶与共享镜像**都**算进去 → 请求数翻倍
                // （R11-B-04 探针实测：3 次请求读成 6 次）。
                val agg = SourceScheduler.aggregateStats(spec.id, market = "")
                val n = agg.ok + agg.fail
                // requests 用**累计**而不是窗口内：散点图要看"这条腿历史上真被打了多少次"，
                // 60 秒窗口会让长时间观察的图变成一堆 0。
                val req = agg.samples
                val w = SourceScheduler.winsOf(spec.id, market = "")
                SourceInfo(
                    id = spec.id,
                    label = spec.label,
                    defaultOff = SourceRegistry.DEFAULT_DISABLED.contains(spec.id),
                    enabled = !off.contains(spec.id),
                    notWired = NOT_WIRED.contains(spec.id),
                    successRate = if (n == 0) -1.0 else agg.ok.toDouble() / n,
                    samples = n,
                    avgMs = agg.avgMs,
                    cooldownMs = SourceScheduler.cooldownRemainingMs(spec),
                    note = spec.note,
                    requests = agg.samples,
                    wins = w,
                    // 分母 0 → -1：与 successRate 同一条纪律（"从没被调用"不是"全失败"）。
                    // 口径与 `legOf` 一致：分母扣掉"该赢没赢"（同批另一条腿先赢，不是失败），
                    // 并封顶 100%（判赢也可能来自零网络的增量/骨架路径）。
                    // 分母边界与 `legOf` 统一（R11-B-05：审计原判"误报"成立——旧写法没坏到算错一个
                    // 方向，但 `.coerceAtLeast(1)` 与腿级 `n-h<=0 → 0.0` 是两套写法，读代码的人会
                    // 得出"分母 ≤0 时一个给 -1、一个给 0"的印象）。现在两条路径同一语义：
                    //   请求 0 → -1（从没被调用，不是全失败）；
                    //   请求 >0 且 分母 ≤0（发了 N 次、一次没赢）→ 0%（不是"未使用"）。
                    //
                    // "该赢没赢"也在这里换成**与 req/ok/w 同作用域**的算法：`hedgedSum` 是按
                    // `src|dataset` 前缀遍历的，键带市场（`src|dataset|cn`）时 `substringAfter('|')`
                    // 会拼出 `dataset|cn`，`hedgedOf` 再拼一次市场就对不上键 → 恒 0。
                    // 跨市场合计等价于 `ok − 胜场`（hedgedOf 的定义就是这个差），所以直接用同一批数字推。
                    hitRate = run {
                        val hedged = (agg.ok - w).coerceAtLeast(0)
                        when {
                            req <= 0 -> -1.0
                            req - hedged <= 0 -> 0.0
                            else -> (w.toDouble() / (req - hedged)).coerceIn(0.0, 1.0)
                        }
                    },
                    tier = spec.tier.name,
                    refused = agg.refused,
                    transport = spec.transport,
                )
            }
        }

        /** 一行摘要（设置页顶部）：「20 条源 · 2 条已停用」。 */
        fun summary(
            disabled: Set<String>? = null,
            enabled: Set<String>? = null,
        ): String {
            val list = snapshot(disabled, enabled)
            val offCount = list.count { !it.enabled }
            val coolCount = list.count { it.cooldownMs > 0L }
            return buildString {
                append(list.size).append(" 条源")
                append(" · ").append(offCount).append(" 条已停用")
                if (coolCount > 0) append(" · ").append(coolCount).append(" 条冷却中")
            }
        }
    }

    /** 源级快照入口（`P0ContractProbe` 在用）。偏好注入点不在这里——在 `App.kt` 启动那一行。 */
    fun get(): GateSourceAdmin = GateSourceAdmin
}


object Freshness {

    /** 报价多久算旧：盘中 5 分钟没有新快照就该标灰（非盘中另按交易日判断）。 */
    const val QUOTE_STALE_MS = 5 * 60_000L

    /** 日 K 末根离今天超过这么多天，视为"陈旧"（停牌/退市/源只给到很早以前）。 */
    const val BARS_STALE_DAYS = 30

    /**
     * 这根日 K 是否陈旧。[today] 默认取 `MarketClock.todayKey()`（`yyyy-MM-dd`）。
     *
     * 注意：陈旧 ≠ 取不到。退市转债的末根本来就在过去，UI 要显示"数据截至 X"而不是"暂无数据"。
     */
    fun isStaleBar(lastDate: String?, today: String = com.ceres.data.clock.MarketClock.todayKey()): Boolean {
        if (lastDate.isNullOrBlank()) return true
        val d = runCatching {
            val a = lastDate.replace("-", "").take(8).toInt()
            val b = today.replace("-", "").take(8).toInt()
            val da = java.time.LocalDate.of(a / 10000, a / 100 % 100, a % 100)
            val db = java.time.LocalDate.of(b / 10000, b / 100 % 100, b % 100)
            java.time.temporal.ChronoUnit.DAYS.between(da, db).toInt()
        }.getOrElse { return true }
        return d > BARS_STALE_DAYS
    }

    /** 这份报价是否已经旧了（[atMs] 是快照落库时间；0 = 未知，按旧处理）。 */
    fun isStaleQuote(atMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        atMs <= 0L || nowMs - atMs > QUOTE_STALE_MS
}
