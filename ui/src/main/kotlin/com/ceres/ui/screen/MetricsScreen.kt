package com.ceres.ui.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import com.ceres.ui.component.statColumns
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.QueryStats
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Bar
import com.ceres.data.FinancialReport
import com.ceres.data.FinancialRow
import com.ceres.data.BoardKind
import com.ceres.data.ConstituentSort
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.getOrNull
import com.ceres.ui.AppState
import com.ceres.ui.chart.Sparkline
import com.ceres.ui.component.NumText
import com.ceres.ui.component.formatPct
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.CapabilityNote
import com.ceres.ui.component.CapabilityKind
import com.ceres.ui.component.StatCell
import com.ceres.ui.component.Tag
import com.ceres.ui.component.currencyCode
import com.ceres.ui.component.isShareUnit
import com.ceres.ui.component.marketTag
import com.ceres.ui.component.formatAmount
import com.ceres.ui.component.formatPrice
import com.ceres.ui.component.rememberDataWithError
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.theme.OsSpacing
import com.ceres.ui.theme.OsTypography
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.fadeSlideIn
import kotlin.math.abs
import kotlin.math.sqrt
import com.ceres.ui.theme.OsShapes
import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange
import com.ceres.ui.component.PullRefreshHost


@Composable
fun MetricsScreen(state: AppState, secid: String, name: String) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    val repo = state.repo

    // 重试：`rememberDataWithError` 只要 key 变就重跑整块加载，所以把计数器编进 key。
    var retry by remember(secid) { mutableIntStateOf(0) }
    // 下拉刷新的"正在刷"：只有重跑成功/失败落地才落回 false（不是定时器）
    var refreshing by remember(secid) { androidx.compose.runtime.mutableStateOf(false) }
    val (data, error) = rememberDataWithError<MetricsData>(
        key = "metrics-$secid-$retry",
        initial = MetricsData(),
    ) {
        try {
        // 保留 Result：整页失败态要把"报价为什么没回来"这句真实原因带出来（m-7）。
        val detailRes = repo.detail(secid)
        val detail = detailRes.getOrNull()
        val barsRes = repo.bars(secid, 101, 120)
        val bars = barsRes.getOrNull().orEmpty()
        val barsErr = (barsRes as? Result.Err)?.message?.takeIf { it.isNotBlank() }
        // 同业：在行业板块里找包含本股的板块。
        //
        // ⚠️ 2026-11-28 查清：这条老路径**命中率只有 5%**（20 只票实测 1/20），不是"偶尔找不到"，
        //    是两个各自都能归零的假设叠在一起：
        //    · 当时 `boards(INDUSTRY, 40)` 走 `fid=f3` 降序 = 今天涨幅前 40 的行业，每天都变
        //      （2026-12-23 2.7.11 起已改为按成交额 `fid=f6` 降序，本节只是历史成因说明）。
        //      实测当时前 10 全是半导体产业链，茅台所在的 `BK0438 食品饮料` 不在里面；
        //    · 即使撞对板块，`constituents(bc, 40)` 取的也是**按涨幅排序的前 40 只**。
        //      `BK0438` 有 132 只成分，600519 不在前 40（前 5 是莲花控股/元祖股份/朱老六…）。
        //
        // 正解是 `qt/slist?spt=3` 直接反查（实测命中 20/20、单只 ~0.3s）：`MarketRepository.boardsOf(secid)`，

        // 它一落地，把下面这几行换成 `repo.boardsOf(secid)` → 取第一个 `BoardKind.INDUSTRY` → `constituents` 即可，
        // 其余（PeerCard 的两态文案、有效样本分母）不用再动。
        //
        // 在它落地之前，这里**不再假装"在找"**：扫前 12 个板块拿到的那批命中率 5% 的结果，
        // 中位数偏差实测 +24.0%（`BK0438` 涨幅序前 100 = 28.49 vs 全量 22.97），
        // 拿有偏样本去做"贵不贵"的判断比不给更坏。所以这一版先只保留"确实找到了"的那条路。
        var peers: List<Quote> = emptyList()
        var boardName: String? = null
        var peersNote: PeersNote? = null
        // 港美期货**没有行业板块这条腿**（`DashboardRepository.boards()` 对这三个市场恒 Err，
        // 见 `GlobalRepository`）：所以这里不是"扫描法没命中"，是"这个市场没有板块，
        // 也就没有个股→板块的归属，同业中位数在结构上算不出来"。
        // 之前一律落进 ScanMissed，文案说"等反查接口接上后这一态会消失"——对港美期货是假承诺
        // （反查接口是 A 股的 `qt/slist?spt=3`，港美走的是另一套分类，且当前根本没接）。
        // 2026-11-28 港美期货专项 T1。
        val noBoardsMarket = marketTag(secid).let { it == "港" || it == "美" || it == "期" }
        // ① 反查通道（2026-11-29 接线）：`boardsOf(secid)` 走 `qt/slist?spt=3`，
        //    实测命中 20/20、单只约 0.3s，**不受"今天涨幅前 40 的行业"限制**。
        //    取第一个 `INDUSTRY` 归属 → 拿该板块成分股（分页到 200）→ 同业集合。
        //    这一条接上后，下面那条扫描法只是"反查没命中"时的退路，不再是主路径。
        var hit: com.ceres.data.Board? = null
        var members: List<Quote> = emptyList()
        var peerNote: String? = null
        // 三态必须真的被构造出来（m-8）：以前反查一律 `.getOrNull().orEmpty()`，
        // 于是「反查失败」「该股没有行业」「拿到板块但成分股取不到」全部塌进 ScanMissed，
        // 文案还承诺"等反查接口接上后这一态会消失"——而反查已于 2026-11-29 接线。
        var lookupErr: String? = null
        var lookupEmpty = false
        var membersErr: String? = null
        if (!noBoardsMarket) {
            val ownRes = repo.boardsOf(secid)
            if (ownRes is Result.Err) lookupErr = ownRes.message.ifBlank { "反查接口未返回" }
            val own = (ownRes as? Result.Ok)?.value.orEmpty()
            if (ownRes is Result.Ok && own.isEmpty()) lookupEmpty = true
            // `slist` 只回 code/name/pct 三样（`EastmoneyEndpoints.slistBoards` 注释写明
            // upCount/netInflow 一律不填），**不带行业/概念分类**（分类号在响应的 f13，不是每行字段）。
            // 所以顺序 = 接口默认的"行业在前"，并靠成分股校验过滤掉概念/地域。
            for (b in own) {
                // 成分股要**分页取全**（`constituents(code, 200)` 只有 100 条/页、且按涨幅排序，
                // 132 只成分的板块里本股经常不在前 100 —— 2026-11-28 实测 L2 命中率 5% 的根因之一）。
                val full = repo.constituentsFull(b.code, ConstituentSort.CAP)
                if (full is Result.Err && membersErr == null) {
                    membersErr = full.message.ifBlank { "成分股接口未返回" }
                }
                val okRows = (full as? Result.Ok)?.value?.rows.orEmpty()
                if (okRows.size > 1 && okRows.any { it.secid == secid }) {
                    hit = b
                    members = okRows
                    val n = (full as? Result.Ok)?.value?.note?.takeIf { it.isNotBlank() }
                    if (n != null) peerNote = n
                    break
                }
            }
        }
        // ② 退路：扫前 12 个行业板块找包含本股的（命中率实测 5%，只在反查没拿到时用）
        if (hit == null && !noBoardsMarket) {
            val industries = repo.boards(BoardKind.INDUSTRY, 40).getOrNull().orEmpty()
            for (b in industries.take(12)) {
                val m = repo.constituents(b.code, 40).getOrNull().orEmpty()
                if (m.size > 1 && m.any { it.secid == secid }) {
                    hit = b; members = m; break
                }
            }
        }
        if (hit != null) {
            peers = members.filter { it.secid != secid }
            boardName = hit.name
        } else if (noBoardsMarket) {
            peersNote = PeersNote.MarketNoBoards
        } else {
            // 反查 + 扫描法都没命中：按**实际发生过的事**分态（不许一律说"没行业"）。
            peersNote = when {
                lookupErr != null -> PeersNote.LookupFailed(lookupErr!!)
                lookupEmpty -> PeersNote.NoIndustry
                membersErr != null -> PeersNote.MembersFailed(membersErr!!)
                else -> PeersNote.ScanMissed
            }
        }
        // 财报单独拿 Result：**不能只取 getOrNull()**，否则"接口失败"和"该市场确实没有财报"
        // 都变成 null，界面只能给同一句话（tdx 审计 P1-3）。
        val fin = repo.financials(secid)
    // 分红记录（2026-11-29 接线）：`dividendsEx` 有实现、有 29/29 探针，但 UI 侧 `.dividends(`

        // 三种"空"必须分开（`DividendList.known` 就是干这个的）：
        //   指数 → known=false「该标的是价格指数」；无已实施记录 → known=false「没有已实施的分红记录」；
        //   取不到 → Err（界面说"可重试"，不能说成"没分红"）。
        val div = repo.dividendsEx(secid, DIVIDEND_ROWS)
        // 个股异动原因（同花顺 `special-data/anomaly-analysis-stock`，只认沪深北）。
        // 2026-11-29 实测：`anomaly-analysis-stock` 与 `anomaly-analysis-list`（含 tag_codes=LIMIT_UP）
        // 在**非交易时段**都回 `code=0 + item=[]`（timestamp 是请求时刻），即"当日数据暂不可用"
        // 也走成功空表 —— 所以这里不把空表说成"这票没有异动"，只在**有异动**时才额外打一次，
        // 且文案明确写"本轮扫描没有返回当日异动记录（盘后可能为空）"。
        val anomaly = repo.anomalies(listOf(secid))
        // 报价优先取详情里的那一条；详情没有时再单独拉报价。两条路分别保留失败原因，
        // 否则界面只能说「这次没有拿到报价」，说不出是详情失败还是报价失败。
        val fallbackQuoteRes: Result<List<Quote>>? =
            if (detail?.quote != null) null else repo.quotes(listOf(secid))
        val quoteValue: Quote? = detail?.quote ?: fallbackQuoteRes?.getOrNull()?.firstOrNull()
        val quoteErr: String? = when {
            quoteValue != null -> null
            detailRes is Result.Err -> buildString {
                append("详情接口：").append(detailRes.message.ifBlank { "未返回原因" })
                if (fallbackQuoteRes is Result.Err) {
                    append("；报价接口：").append(fallbackQuoteRes.message.ifBlank { "未返回原因" })
                } else if (fallbackQuoteRes is Result.Ok) {
                    append("；报价接口成功返回，但没有这一只")
                }
            }
            fallbackQuoteRes is Result.Err -> "报价接口：" + fallbackQuoteRes.message.ifBlank { "未返回原因" }
            else -> "接口成功返回但没有这一只的报价"
        }
        val payload = MetricsData(
            quote = quoteValue,
            bars = bars,
            barsError = barsErr,
            detailError = quoteErr,
            peers = peers,
            boardName = boardName,
            peersNote = peersNote,
            financials = fin.getOrNull(),
            finError = (fin as? Result.Err)?.message,
            finLoaded = true,
            dividends = div.getOrNull(),
            dividendError = (div as? Result.Err)?.message,
            dividendLoaded = true,
            anomalies = anomaly.getOrNull(),
            anomalyError = (anomaly as? Result.Err)?.message,
            anomalyLoaded = true,
            loaded = true,
        )
        // m-7：整页失败态以前**不可达**——这个 lambda 末尾永远是 `Result.Ok(...)`，

        // 判据：四块主数据（报价 / 日线 / 同业 / 财报）**一块都没拿到**才算整页失败；
        // 只要有一块有内容就保持"部分可用"，让缺的那块自己说缺（部分 ≠ 全部）。
        val usable = payload.quote != null || bars.isNotEmpty() || peers.isNotEmpty() ||
            (payload.financials?.rows?.isNotEmpty() == true) ||
            !payload.dividends?.rows.isNullOrEmpty() ||
            !payload.anomalies?.rows.isNullOrEmpty()
        if (!usable) {
            val why = listOfNotNull(
                quoteErr?.takeIf { it.isNotBlank() }?.let { "报价：$it" },
                barsErr?.let { "日线：$it" },
                lookupErr?.let { "同业：$it" },
                (fin as? Result.Err)?.message?.takeIf { it.isNotBlank() }?.let { "财报：$it" },
            ).joinToString("；")
            Result.Err(
                "这一页的取数全都没回来（报价、日线、同业、财报都为空）。" +
                    (if (why.isNotBlank()) why else "接口没有给出具体原因，通常是断网或数据源限流。") +
                    " 可以点重试重新拉一次。",
            )
        } else Result.Ok(payload)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 数据层契约要求返回 Result，但真的抛异常时不能把整页卡在「初始空值」上：
            // 捕获后走同一个 Err 通道，错误态才真正可达（G-11）。
            Result.Err("指标取数异常：${e.message ?: e.javaClass.simpleName}。可以点重试重新拉一次。")
        }
    }

    // 数据（或错误）落地 = 这次重跑已经回来，下拉指示器收回（不是定时器）
    androidx.compose.runtime.LaunchedEffect(retry, data, error) {
        if (refreshing) refreshing = false
    }


    // 只报**取不到**（`data.*Error` 非空），不报"确实没有"（`known=false` / 空表）：
    // 后者是正确答案，报上去只会让后端去补一件永远补不到的事（分红清单对指数恒为空正是这种）。
    LaunchedEffect(secid, data.finError, data.dividendError, data.anomalyError) {
        val sym = com.ceres.data.MarketMode.of(secid)
        if (data.finError != null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.METRICS, sym, "financials", have = 0, why = "财报取不到",
            )
        }
        if (data.dividendError != null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.METRICS, sym, "dividends", have = 0, why = "分红取不到",
            )
        }
        if (data.anomalyError != null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.METRICS, sym, "anomaly", have = 0, why = "异动原因取不到",
            )
        }
    }

    val q = data.quote
    // 财报金额是原币：港美这条腿给的是 HKD/USD，A 股与期货给元（m-9）。
    val finUnit = currencyCode(q?.secid ?: secid) ?: "元"

    Column(
        Modifier
            .widthIn(max = OsMetrics.contentMaxWidth)
            .fillMaxSize()
            .background(cs.background)
            .statusBarsPadding(),
    ) {
        // 顶栏：与个股页/资讯页同一套 push 页语汇
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = cs.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    // 标题必须跟下面的数字同源：数字来自 `data.quote`（按 secid 取），
                    // 名字却用路由传进来的参数，港美预览键一错位就变成"苹果的标题 + 茅台的数字"（视觉审计 P0-4）。
                    q?.name?.takeIf { it.isNotBlank() } ?: name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1,
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "关键指标 · 估值 / 同业 / 财报",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    if (q != null && q.code.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Tag(q.code, cs.onSurfaceVariant)
                    }
                }
            }
            if (q != null) {
                Column(horizontalAlignment = Alignment.End) {
                    val qTone = com.ceres.ui.component.quoteTone(q, pal)
                    NumText(if (q.hasPrice) formatPrice(q.price) else "—", qTone, 17.sp, FontWeight.SemiBold)
                    NumText(q.pctText, qTone, 12.sp, FontWeight.Medium)
                }
            }
        }
        Spacer(Modifier.height(6.dp))

        if (error != null && q == null) {
            ErrorState(error, onRetry = { retry++ }, onBack = { state.back() })
            return@Column
        }
        // 首载中：初始空值不是「确实没有」，不能直接铺一屏破折号（G-11）。
        if (error == null && !data.loaded) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "正在读取指标数据…",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
            return@Column
        }

        // 下拉刷新（B-117）：指标页的刷新出口是 retry（rememberDataWithError 按 key 重跑整块加载）。
        // 指示器必须与请求**同寿**：原来写死 `isRefreshing = false`，拉下去圈永远不转，

        PullRefreshHost(
            isRefreshing = refreshing,
            onRefresh = { refreshing = true; retry++ },
            modifier = Modifier.fillMaxSize(),
        ) {
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(start = OsSpacing.pageHorizontal, end = OsSpacing.pageHorizontal, top = 4.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            // 刷新失败但上次数据还在：不能把失败吞掉当成"页面正常"。
            if (error != null) {
                item {
                    CapabilityNote(
                        title = "这次刷新失败：$error",
                        detail = "下面显示的是上次成功取到的数据，不是这次刚拉到的。点各卡片里的重试可以重新拉取。",
                        compact = true,
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }
            // 每块缺失的原因/汇总：未取到 / 该市场不支持 / 该源不提供 / 成功但为空，分开写。
            item { MetricsGapSummary(metricsGaps(data)) }

            item {
                Column(Modifier.fadeSlideIn(0)) {
                    SectionHeader("估值与规模")
                    ValuationCard(q, error = data.detailError) { retry++ }
                }
            }

            item {
                Column(Modifier.fadeSlideIn(1)) {
                    SectionHeader("同业对比", trailing = data.boardName?.let { b -> { Tag(b, pal.accent) } })
                    PeerCard(q, data.peers, data.boardName, data.peersNote) { retry++ }
                }
            }

            item {
                Column(Modifier.fadeSlideIn(2)) {
                    SectionHeader("行情衍生", trailing = { Tag("由日线计算", pal.flat) })
                    DerivedCard(data.bars, data.barsError) { retry++ }
                }
            }

            item {
                Column(Modifier.fadeSlideIn(3)) {
                    SectionHeader("财务摘要", trailing = data.financials?.let { r -> { Tag("${r.rows.size} 期 · 累计口径", pal.flat) } })
                    FinancialSummaryCard(
                        report = data.financials,
                        error = data.finError,
                        loaded = data.finLoaded,
                        onRetry = { retry++ },
                        unit = finUnit,
                    )
                }
            }

            item {
                Column(Modifier.fadeSlideIn(4)) {
                    SectionHeader("财报分析")
                    FinancialAnalysisCard(
                        report = data.financials,
                        error = data.finError,
                        loaded = data.finLoaded,
                        onRetry = { retry++ },
                        unit = finUnit,
                    )
                }
            }

            // 分红记录（2026-11-29 新增）：`dividendsEx` 早就有实现，界面上一直没入口。
            item {
                Column(Modifier.fadeSlideIn(5)) {
                    SectionHeader(
                        "分红记录",
                        trailing = data.dividends?.takeIf { it.rows.isNotEmpty() }
                            ?.let { l -> { Tag("最近 ${l.rows.size} 期 · 每股派息", pal.flat) } },
                    )
                    DividendCard(data.dividends, data.dividendError, data.dividendLoaded, secid)
                }
            }

            item {
                Column(Modifier.fadeSlideIn(6)) {
                    SectionHeader("个股异动原因")
                    AnomalyCard(data.anomalies, data.anomalyError, data.anomalyLoaded)
                }
            }

            item {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(Icons.Outlined.Info, null, tint = cs.onSurfaceVariant, modifier = Modifier.width(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "数据来源：东方财富 · 财报为累计口径 · 报价与 K 线为实时接口；同业样本取所属行业板块成分股。不构成投资建议。",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        lineHeight = 16.sp,
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        }
    }
}

// ─── 数据 ─────────────────────────────────────────────────────────────────────────────────────

private data class MetricsData(
    val quote: Quote? = null,
    val bars: List<Bar> = emptyList(),
    /** 日线接口的失败原文；null = 成功（可能为空）。 */
    val barsError: String? = null,
    /** 报价（详情或独立报价接口）没拿到的原因；null = 拿到。 */
    val detailError: String? = null,
    val peers: List<Quote> = emptyList(),
    val boardName: String? = null,
    /** 同业那块的"为什么没有"；null = 正常拿到（或还没算）。见 [PeersNote] 的三态。 */
    val peersNote: PeersNote? = null,
    val financials: FinancialReport? = null,
    /** 财报接口的失败文案；null 表示成功或还没回来。 */
    val finError: String? = null,
    /** 财报接口是否已回过（成功或失败都算）。用来区分「加载中」和「确实没有」。 */
    val finLoaded: Boolean = false,
    /** 分红记录（带空缺原因）；null = 还没回来。见 [com.ceres.data.DividendList.known]。 */
    val dividends: com.ceres.data.DividendList? = null,
    val dividendError: String? = null,
    val dividendLoaded: Boolean = false,
    /** 个股异动原因；null = 还没回来。空表 ≠ 这票没有异动（见卡片文案）。 */
    val anomalies: com.ceres.data.hithink.AnomalyList? = null,
    val anomalyError: String? = null,
    val anomalyLoaded: Boolean = false,
    /** 这一轮取数是否已经回来（成功或失败）。false = 首载中，不能当成「确实没有」。 */
    val loaded: Boolean = false,
)

/** 分红记录最多展示几期：源一次可给 80，界面上超过 10 期就没人在看了。 */
private const val DIVIDEND_ROWS = 10


private sealed interface PeersNote {
    data class LookupFailed(val message: String) : PeersNote
    data object NoIndustry : PeersNote
    data class MembersFailed(val message: String) : PeersNote
    data object ScanMissed : PeersNote
    data object MarketNoBoards : PeersNote
}

/** 缺口的性质：本次失败可重试 / 该市场或该源根本没有这项能力 / 成功但为空或样本不足。 */
private enum class GapKind(val label: String) {
    NOT_FETCHED("本次未取到（可重试）"),
    UNSUPPORTED("该市场/该源不支持"),
    EMPTY("成功但为空/样本不足"),
}

private data class GapRow(val block: String, val kind: GapKind, val detail: String)


internal fun humanizeFundamentalErr(raw: String?): String {
    val s = raw.orEmpty().trim()
    if (s.isEmpty()) return "接口没有返回具体原因"
    if (s.contains("not supported", ignoreCase = true) ||
        s.contains("unsupported", ignoreCase = true) ||
        s.contains("未实现", ignoreCase = true)
    ) return "该数据源暂未提供财报数据"
    // 去掉 `xxx()` 这类内部方法签名（"financials() 超时" → "接口 超时"），但不改写其余措辞：
    // 数据层的中文原因（"源限流，2 分钟后重试"）本身就是人话，翻译反而会丢信息。
    return s.replace(Regex("[A-Za-z_][A-Za-z0-9_.]*\\(\\)"), "接口")
}

private fun gapKindOf(message: String?): GapKind {
    val m = message.orEmpty()
    val marks = listOf("不支持", "不提供", "暂不提供", "未接入", "not supported", "unsupported")
    return if (marks.any { m.contains(it, ignoreCase = true) }) GapKind.UNSUPPORTED else GapKind.NOT_FETCHED
}

private fun missingQuoteLabels(q: Quote): List<String> = buildList {
    if (q.marketCap <= 0.0) add("总市值")
    if (q.floatCap <= 0.0) add("流通市值")
    if (q.pe == 0.0) add("市盈率")
    if (q.pb <= 0.0) add("市净率")
    if (q.turnover <= 0.0) add("换手率")
    if (q.amplitude <= 0.0) add("振幅")
}

private fun metricsGaps(d: MetricsData): List<GapRow> {
    val out = mutableListOf<GapRow>()
    // ① 估值与规模
    if (d.loaded) {
        val q = d.quote
        if (q == null) {
            val e = d.detailError?.takeIf { it.isNotBlank() } ?: "接口没有返回具体原因"
            out += GapRow("估值与规模", gapKindOf(e), "报价没拿到：$e")
        } else {
            val missing = missingQuoteLabels(q)
            if (missing.isNotEmpty()) {
                out += GapRow("估值与规模", GapKind.EMPTY, "报价取到了，但这次缺 ${missing.joinToString("、")}（显示 —，不是 0）")
            }
        }
    }
    // ② 日线衍生
    if (d.loaded) {
        val err = d.barsError
        when {
            d.bars.isEmpty() && err != null ->
                out += GapRow("行情衍生", gapKindOf(err), "日线接口：$err")
            d.bars.isEmpty() ->
                out += GapRow("行情衍生", GapKind.EMPTY, "日线接口成功返回，但 0 根日线")
            d.bars.size < 8 ->
                out += GapRow("行情衍生", GapKind.EMPTY, "只有 ${d.bars.size} 根日线（至少需 8 根）→ 近20/60日、波动、回撤都算不出")
            d.bars.size <= 20 ->
                // 8~20 根：**近 20 日也算不出**（要 21 根）。以前这档也写"近 20 日可算"，
                // 于是页面上写着一列数字、底下是「—」（R4 E-04）。
                out += GapRow("行情衍生", GapKind.EMPTY, "日线 ${d.bars.size} 根：近 20 日与近 60 日都算不出（需 21 / 61 根），只有当日与波动可算")
            d.bars.size < 61 ->
                out += GapRow("行情衍生", GapKind.EMPTY, "日线 ${d.bars.size} 根：近 60 日显示 —（需 61 根）；近 20 日与波动/回撤可算")
        }
    }
    // ③ 同业对比
    if (d.loaded && d.peers.isEmpty()) {
        when (val n = d.peersNote) {
            is PeersNote.MarketNoBoards ->
                out += GapRow("同业对比", GapKind.UNSUPPORTED, "该市场的板块腿未接入（数据源有港美分类，是本应用这条腿没接）")
            is PeersNote.LookupFailed ->
                out += GapRow("同业对比", GapKind.NOT_FETCHED, "行业归属反查失败：${n.message}")
            is PeersNote.MembersFailed ->
                out += GapRow("同业对比", GapKind.NOT_FETCHED, "拿到板块但成分股失败：${n.message}")
            PeersNote.NoIndustry ->
                out += GapRow("同业对比", GapKind.EMPTY, "反查成功，但该股没有行业分类")
            PeersNote.ScanMissed ->
                out += GapRow("同业对比", GapKind.NOT_FETCHED, "反查拿到板块，但成分股列表里没找到它")
            null ->
                out += GapRow("同业对比", GapKind.EMPTY, "接口成功返回但同业列表为空")
        }
    }
    // ④ 财报
    if (d.finLoaded) {
        val err = d.finError
        when {
            err != null -> {
                val kind = if (err.contains("暂不提供财报")) GapKind.UNSUPPORTED else gapKindOf(err)

                out += GapRow("财报", kind, "财报接口：${humanizeFundamentalErr(err)}")
            }
            else -> {
                val report = d.financials
                if (report == null || report.isEmpty) {
                    out += GapRow("财报", GapKind.EMPTY, "接口成功返回，但没有报表行")
                }
            }
        }
    }
    // ⑤ 分红记录
    if (d.dividendLoaded) {
        val err = d.dividendError
        val list = d.dividends
        when {
            err != null -> out += GapRow("分红记录", gapKindOf(err), "分红接口：$err")
            list == null -> out += GapRow("分红记录", GapKind.EMPTY, "接口成功返回，但没有分红结果")
            list.rows.isEmpty() -> {
                val detail = list.note.ifBlank {
                    if (list.known) "成功返回，但没有已实施的分红记录" else "未取得可用的分红记录"
                }
                val kind = if (!list.known && gapKindOf(detail) == GapKind.UNSUPPORTED) GapKind.UNSUPPORTED else GapKind.EMPTY
                out += GapRow("分红记录", kind, detail)
            }
        }
    }
    // ⑥ 个股异动原因
    if (d.anomalyLoaded) {
        val err = d.anomalyError
        val list = d.anomalies
        when {
            err != null -> out += GapRow("个股异动原因", gapKindOf(err), "异动接口：$err")
            list == null -> out += GapRow("个股异动原因", GapKind.EMPTY, "接口成功返回，但没有异动结果")
            list.rows.isEmpty() -> {
                if (list.notCn > 0) {
                    out += GapRow("个股异动原因", GapKind.UNSUPPORTED, "该市场不在覆盖范围（接口只覆盖沪深北，非沪深北被滤掉 ${list.notCn} 只）")
                } else {
                    val detail = list.note.ifBlank { "本轮没有返回当日异动记录（盘后/非交易日可能为空）" }
                    out += GapRow("个股异动原因", GapKind.EMPTY, detail)
                }
            }
        }
    }
    return out
}

@Composable
private fun MetricsGapSummary(rows: List<GapRow>) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "数据缺口汇总",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface,
                modifier = Modifier.weight(1f),
            )
            Tag(if (rows.isEmpty()) "六块都取到" else "${rows.size} 块有缺口", if (rows.isEmpty()) pal.flat else pal.accent)
        }
        Spacer(Modifier.height(8.dp))
        if (rows.isEmpty()) {
            EmptyLine("报价 / 日线 / 同业 / 财报 / 分红 / 异动 六块都成功返回了；个别格为空时会在各自卡片里标出（不是 0）。")
        } else {
            rows.forEachIndexed { i, r ->
                if (i > 0) Spacer(Modifier.height(7.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Text(
                        r.block,
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurface,
                        modifier = Modifier.width(82.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            r.kind.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (r.kind == GapKind.NOT_FETCHED) pal.flat else cs.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            r.detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "未取到 = 这次失败，点对应卡片的重试可重新拉；不支持 = 该市场/该源没有这项能力，重试不会变；破折号表示缺值，不代表 0。",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                lineHeight = 15.sp,
            )
        }
    }
}

private fun pctOver(bars: List<Bar>, n: Int): Double? {
    if (bars.size <= n) return null
    val last = bars.last().close
    val base = bars[bars.size - 1 - n].close
    if (base <= 0.0) return null
    return pctChange(last, base, PctBasis.REF)   // 口径：相对 N 根之前的收盘
}

/** 年化波动率：日收益率标准差 × √242（A 股一年约 242 个交易日）。 */
private fun annualVolatility(bars: List<Bar>, n: Int = 60): Double? {
    if (bars.size < 8) return null
    val tail = bars.takeLast(n.coerceAtMost(bars.size))
    val rets = tail.zipWithNext { a, b -> if (a.close > 0) b.close / a.close - 1.0 else 0.0 }
    if (rets.size < 4) return null
    val mean = rets.average()
    val varSum = rets.sumOf { (it - mean) * (it - mean) } / (rets.size - 1)
    return sqrt(varSum) * sqrt(242.0) * 100.0
}

/** 最大回撤（正数百分比）：区间内从峰值到谷底的最大跌幅。 */
private fun maxDrawdown(bars: List<Bar>): Double? {
    if (bars.size < 8) return null
    var peak = Double.NEGATIVE_INFINITY
    var worst = 0.0
    bars.forEach { b ->
        if (b.close > peak) peak = b.close
        if (peak > 0) {
            val dd = (peak - b.close) / peak
            if (dd > worst) worst = dd
        }
    }
    return worst * 100.0
}


private fun isIndexQuote(secid: String): Boolean =
    // 收敛到唯一判据（2026-11-28）：本文件此前按「1+000 / 0+399」自己猜，
    // 覆盖不到 `1.000001` 之外的写法，也与 `Units.kindOf` 的品种表两天两头打架。
    com.ceres.data.units.Units.kindOf(secid) == com.ceres.data.units.SecurityKind.INDEX


private const val MIN_PEER_SAMPLE = 20

private fun median(xs: List<Double>): Double? {
    val v = xs.filter { it > 0.0 }.sorted()
    if (v.isEmpty()) return null
    val m = v.size / 2
    return if (v.size % 2 == 1) v[m] else (v[m - 1] + v[m]) / 2.0
}

// ─── 卡片 ─────────────────────────────────────────────────────────────────────────────────────

/**
 * 金额类统计格：值为 `formatAmount` 的紧凑写法，港美在数字后面挂一个 8sp 的币种小字。
 * 不用 `StatCell` 拼字符串 —— 70dp 宽的格子里 13sp 的「278.6亿 USD」会被切掉尾巴。
 */
@Composable
private fun MoneyStat(label: String, amount: Double, currency: String?, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            NumText(
                if (amount > 0) formatAmount(amount) else "—",

                if (amount > 0) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant,
                13.sp, FontWeight.Medium, align = TextAlign.Start,
            )
            if (currency != null && amount > 0) {
                Text(
                    " " + currency,
                    fontSize = 8.sp,
                    lineHeight = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ValuationCard(q: Quote?, error: String? = null, onRetry: () -> Unit = {}) {
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth()) {
        if (q == null) {
            // 本页现在**有**下拉刷新（PullRefreshHost 在 LazyColumn 外层），但提示仍优先指卡片内的按钮：

            val reason = error?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "（接口没有返回具体原因）"
            EmptyLine("这次没有拿到报价$reason。估值几格因此为空（不是 0）；点下面的重试会重新拉一次。")
            Spacer(Modifier.height(8.dp))
            OsButton("重试", onClick = onRetry, style = OsButtonStyle.Tonal)
            return@OsCard
        }
        // 港美的金额是原币种，必须带后缀。后缀会让「119.61亿 HKD」这类值在 4 列栅格里被切掉尾巴
        // （实拍过：HKD 只剩 HKD 的 H 和 K），所以港美改成 3 列一行，A 股保持 4 列。
        val cc = currencyCode(q.secid)
        val shareUnit = isShareUnit(q.secid)
        // A-022：列数按"有效宽度"降级 —— 系统字体 200% 时四格栅格里标题与值会互相压字，
        // 降成 2 列/1 列（而不是靠缩字号硬塞，那样 13sp 会缩到读不清）。
        val wantCols = if (cc != null) 3 else 4
        val fs = LocalDensity.current.fontScale
        val cells: List<Pair<String, String>> = buildList {
            add("总市值" to if (q.marketCap > 0) formatAmount(q.marketCap) else "—")
            add("流通市值" to if (q.floatCap > 0) formatAmount(q.floatCap) else "—")
            // 三态：>0 数值 / <0 真亏损 / ==0 该源不给这一列（`Quote.pe` 的 0 是"没有"）
            //
            // ⚠️ 标签不许写「TTM」（m-1）：这一格来自 `Quote.pe`，主源是东财 `f9` = **市盈率(动)**，

            // 主源为空时备用腿（同花顺/tushare）补的是 `pe_ttm` —— 同一格可能混两种口径，
            // 所以只敢写口径中性的「市盈率」，并在卡片底部把这件事说出来。
            add("市盈率" to when {
                q.pe > 0.0 -> String.format(java.util.Locale.US, "%.2f", q.pe)
                q.pe < 0.0 -> "亏损"
                else -> "—"
            })
            add("市净率" to if (q.pb > 0) String.format(java.util.Locale.US, "%.2f", q.pb) else "—")
            add("换手率" to if (q.turnover > 0) String.format(java.util.Locale.US, "%.2f%%", q.turnover) else "—")
            add("振幅" to if (q.amplitude > 0) String.format(java.util.Locale.US, "%.2f%%", q.amplitude) else "—")
            if (shareUnit) {
                // 港美没有涨跌停：原来这里印了一对红绿「—」，读者会以为数据掉了。
                // 换成本市场真有的两格（昨收 / 成交额）。
                add("昨收" to if (q.prevClose > 0) formatPrice(q.prevClose) else "—")
                add("成交额" to if (q.amount > 0) formatAmount(q.amount) else "—")
            } else if (isIndexQuote(q.secid)) {
                // 指数没有涨跌停（交易所不给指数设涨跌幅限制），`limitUp/limitDown` 恒为 0；
                // 印一对「—」会被读成"数据没取到"。与港美同一处理：换成本市场真有的两格。
                add("昨收" to if (q.prevClose > 0) formatPrice(q.prevClose) else "—")
                add("成交额" to if (q.amount > 0) formatAmount(q.amount) else "—")
            } else {
                add("涨停价" to if (q.limitUp > 0) formatPrice(q.limitUp) else "—")
                add("跌停价" to if (q.limitDown > 0) formatPrice(q.limitDown) else "—")
            }
        }
        // 列数在约束里算（`maxWidth` 才是这一格的真实可用宽度；fontScale 从 density 取）
        BoxWithConstraints(Modifier.fillMaxWidth()) {
        val perRow = statColumns(maxWidth.value, fs, max = wantCols)
        cells.chunked(perRow).forEachIndexed { rowIdx, row ->
            if (rowIdx > 0) Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { (label, value) ->
                    val money = label == "总市值" || label == "流通市值" || label == "成交额"
                    val color = when (label) {
                        "涨停价" -> pal.up
                        "跌停价" -> pal.down
                        else -> Color.Unspecified
                    }
                    StatCell(
                        label, value, Modifier.weight(1f), color,
                        // 值缺失时别印「— USD」：读起来像单位丢了，实际是本市场不提供这格
                        suffix = if (money && value != "—") cc else null,
                    )
                }
                // 行不满时补空位，保持列宽对齐（例如港美最后一行的「昨收/成交额」只有两格）
                repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        }
        val missingCells = cells.filter { it.second == "—" }.map { it.first }
        if (missingCells.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                "「${missingCells.joinToString("、")}」显示 —：这条源这次没给该字段（不是 0）；点重试会重新拉取。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 15.sp,
            )
        }
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(10.dp))
        // 口径必须标来源（m-1）：这一格不是"TTM"，也不能保证整格都是同一口径。
        Text(
            "口径：市盈率取自主源 f9（动态 PE，按当期年化折算）；主源为空时由备用源补 TTM —— 两种口径可能混在同一格里，所以这里不标 TTM。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 15.sp,
        )
        Spacer(Modifier.height(8.dp))
        // 三项**这个数据源永远没有**，不是"这次没取到"：按规则②整块换成能力说明，
        // 不许让它们以破折号的形式混在栅格里（一屏几十个「—」会被读成"整页坏了"）。
        // r7s-06：措辞原来断言"该数据源不提供股息率"，而同一只票的个股页明明给出
        // 「股息率 3.50%（按 2025 年度分红 每股 51.98 元 计算）」——两页对同一事实两套说法。
        // 真相是**腿**不同：估值腿（这条）不给，个股页那个数是用**分红腿**的记录算出来的。
        // 所以这里改说"这条腿不给 + 哪里能给"，别把"这条腿没有"写成"这个数据源没有"。
        CapabilityNote(
            title = "市销率、EV/EBITDA：估值腿不给（股息率见个股页）",
            detail = "估值腿只给总市值/流通市值/PE/PB/换手/振幅六项，PS 与 EV/EBITDA 需要财报明细口径，免费通道不给。" +
                "股息率这条腿也不给，但个股页会按分红记录另算一个（口径是\"每股分红 ÷ 现价\"，" +
                "与估值源的 TTM 口径不同，看到数不一样不是谁算错了）。",
            compact = true,
        )
    }
}

@Composable
private fun PeerCard(q: Quote?, peers: List<Quote>, boardName: String?, note: PeersNote?, onRetry: (() -> Unit)? = null) {
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth()) {
        if (peers.isEmpty()) {
            // 四态分开说（不许合成一句"暂无同业"）：
            //   接口挂了 ≠ 该股没有行业分类 ≠ 取到了板块但成分股没回来 ≠ 旧扫描法没扫到
            when (note) {
                is PeersNote.LookupFailed -> CapabilityNote(
                    title = "没能查到该股的行业归属（数据源暂时不可用）",
                    detail = "反查接口这次没返回：${note.message}。这是「没取到」，不是「这只票没有行业分类」。",
                    actionLabel = if (onRetry != null) "重试" else null,
                    onAction = onRetry,
                )
                PeersNote.NoIndustry -> CapabilityNote(
                    title = "该股暂无行业分类",
                    detail = "反查成功，但数据源没有给它归入任何行业板块（指数、ETF、次新股常见）。" +
                        "没有分类就没法算同业中位数，这里不做替代估算。",
                    kind = CapabilityKind.MISSING,
                )
                is PeersNote.MembersFailed -> CapabilityNote(
                    title = "拿到了板块「${boardName ?: "—"}」，但成分股没取到",
                    detail = "成分股接口这次失败：${note.message}。板块归属是查到的，缺的只是成员列表。",
                    actionLabel = if (onRetry != null) "重试" else null,
                    onAction = onRetry,
                )
                PeersNote.ScanMissed, null -> CapabilityNote(
                    // ⚠️ 旧文案说"用的是扫前 12 个板块的旧办法，等反查接口接上后这一态会消失"——
                    // 反查 2026-11-29 已接线（命中 20/20），这句话既过期又许诺了一件不会发生的事（m-8）。
                    // 现在这一态的含义只剩一个：「反查拿到了板块归属，但成分股里没找到它」。
                    title = "这次没在所属板块的成分股里找到它",
                    detail = "反查拿到了该股的板块归属，但这些板块的成分股列表里没有它（成分股接口可能只回了前几页）。" +
                        "这是「这次没取到」，不是「这只票没有行业分类」—— 点重试会重新反查一次。",
                    actionLabel = if (onRetry != null) "重试" else null,
                    onAction = onRetry,
                )
                // 港美期货：不是"没取到"，是**这条腿在当前仓库里不存在**（2026-11-28 T1 已实测）。
                // 能力差异态：actionLabel 留空 —— 重试必然同样结果（R5 不许给假承诺）。
                //
                // ⚠️ 措辞要分两层（lead 2026-11-28 ⑤）：数据源**有**港美板块（`slist` 对
                // `116.00700` 回 `f13=201 HK28 软件服务`、`105.AAPL` 回 `f13=202 US8 信息技术`），
                // 是**我们的 `boards()` 这条腿没接**（对港/美/期恒 Err）。
                // 所以这里不许写"港股美股没有行业分类"——那是把"我们没接"说成"数据源没有"。
                PeersNote.MarketNoBoards -> CapabilityNote(
                    title = "该市场的板块腿还没接入，同业中位数算不出来",
                    detail = "港股/美股在数据源那边有自己的交易所行业分类（港股 `HK28 软件服务`、" +
                        "美股 `US8 信息技术` 之类），但本应用的板块腿只接了东财 A 股行业，港美这条路还没通。" +
                        "没有板块归属就没有同业样本，这里不做替代估算，也不会因为刷新而出现。",
                    kind = CapabilityKind.MISSING,
                )
            }
            return@OsCard
        }
        // 分母必须写"有效 N 只 / 共 M 只"：`peers.size` 含 PE 不可用的行（亏损股），

        // 实测 `BK0438 食品饮料` 全量 132 只里只有 106 只有效 PE。
        val peValid = peers.count { it.pe > 0.0 }
        val pbValid = peers.count { it.pb > 0.0 }

        // 转錨实测（2000 次重抽），n=20 时中位数与全量的偏差**仍有 79% 的概率超过 5%**，
        // n=3 时偏差中位数就有 25%。典型反例：某票被归进"电动乘用车"这种 3 只成分股的细分块，
        // 有效 PE 只有 1 只 —— 那不是"不准"，是**没有分母**。
        // 所以 `有效样本 < MIN_PEER_SAMPLE` 时中位数一律当 `null`（PeerBar 无刻度、compareLine

        val peMedian = if (peValid >= MIN_PEER_SAMPLE) median(peers.map { it.pe }) else null
        val pbMedian = if (pbValid >= MIN_PEER_SAMPLE) median(peers.map { it.pb }) else null
        val tooFew = peValid < MIN_PEER_SAMPLE
        Text(
            "同业 ${peers.size} 只 · 有效 PE ${peValid} 只 · 板块「${boardName ?: "—"}」",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (q == null) {
            Spacer(Modifier.height(6.dp))
            Text(
                "本股报价这次没取到：PE / PB 一格显示 —（不是 0），因此不做同业比较；同业列表本身已取到。",
                style = MaterialTheme.typography.labelSmall,
                color = pal.flat,
                lineHeight = 15.sp,
            )
        }
        if (tooFew) {
            Spacer(Modifier.height(8.dp))
            Text(
                "样本不足（有效 PE ${peValid} 只，少于 ${MIN_PEER_SAMPLE} 只）→ 不显示同业中位数。" +
                    "小样本中位数不可信：实测 20 只样本时仍有 79% 的概率与全板块中位数相差 5% 以上。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 19.sp,
            )
        } else {
            Spacer(Modifier.height(10.dp))
            // 同 m-1：`Quote.pe` 不是 TTM 口径，同业这一行也不许写 TTM。
            PeerBar("市盈率", q?.pe ?: 0.0, peMedian, pal)
            Spacer(Modifier.height(10.dp))
            PeerBar("市净率", q?.pb ?: 0.0, pbMedian, pal)
        }
        // A-009：`tooFew` 时上面已经用两句说过"样本不足→不给中位数"，
        // 这里再调 `compareLine()` 会把同一句"有效样本只有 N 只，中位数不可信"打印第二遍。
        // 结论行只在**能给出比较**时才有存在意义（样本不足时它没有第二个结论可给）。
        if (!tooFew) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(10.dp))
            Text(
                compareLine(q?.pe ?: 0.0, peMedian, peValid, peers.size, pbValid),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 19.sp,
            )
        }
    }
}

/** 值 vs 同业中位数：一条轨道 + 中位数刻度。轨长按「值 / max(值, 中位数×2)」归一。 */

private fun compareLine(pe: Double, med: Double?, peValid: Int, total: Int, pbValid: Int): String {
    if (pe <= 0.0) return "本股 PE 不可用（亏损或数据缺失），不与同业比较"
    // 样本不足与"中位数取失败"是两件事，必须分开说：前者是**结论不可信**，

    if (peValid < MIN_PEER_SAMPLE) {
        return "同业有效样本只有 $peValid 只（少于 $MIN_PEER_SAMPLE 只），中位数不可信，这里不做估值比较"
    }
    if (med == null || med <= 0.0) return "同业中位数不可用，不做估值比较"
    val rel = pctChange(pe, med, PctBasis.REF) ?: return "同业中位数不可用，不做估值比较"   // 口径：相对同业中位
    val denom = if (peValid == total) {
        "口径为市盈率（非 TTM），样本 $peValid 只、已剔除亏损股"
    } else {
        "口径为市盈率（非 TTM），中位数只用有效 $peValid 只 / 共 $total 只（剔除亏损与缺值）"
    }
    val pbNote = if (pbValid < total) "；市净率有效 $pbValid 只" else ""
    return when {
        abs(rel) < 3.0 -> String.format(java.util.Locale.US, "PE 与同业中位数基本持平（差 %.1f%%，%s%s）", rel, denom, pbNote)
        rel < 0.0 -> String.format(java.util.Locale.US, "PE 低于同业中位数 %.1f%%，估值相对便宜（%s%s）", -rel, denom, pbNote)
        else -> String.format(java.util.Locale.US, "PE 高于同业中位数 %.1f%%，估值相对偏贵（%s%s）", rel, denom, pbNote)
    }
}

@Composable
private fun PeerBar(label: String, value: Double, med: Double?, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    val hasValue = value > 0.0
    val top = maxOf(value, (med ?: 0.0) * 2.0, 1.0)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, modifier = Modifier.width(72.dp))
        Box(
            Modifier
                .weight(1f)
                .height(8.dp)
                .clip(OsShapes.pill)
                .background(cs.surfaceContainerHighest),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                if (hasValue) {
                    val frac = (value / top).toFloat().coerceIn(0f, 1f)
                    drawRoundRect(
                        color = pal.accent,
                        topLeft = Offset(0f, 0f),
                        size = Size(w * frac, h),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(h / 2f),
                    )
                }
                if (med != null && med > 0.0) {
                    val x = (w * (med / top).toFloat()).coerceIn(0f, w - 1f)
                    drawLine(
                        color = cs.onSurfaceVariant,
                        start = Offset(x, 0f),
                        end = Offset(x, h),
                        strokeWidth = OsSpacing.hairline.value * density,
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            if (hasValue) String.format(java.util.Locale.US, "%.2f", value) else "—",
            style = OsTypography.DeltaSmall,
            // 破折号走 onSurfaceVariant（与 MetricsScreen:927 的 AnalysisRow 同口径）
            color = if (hasValue) cs.onSurface else cs.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.width(44.dp),
        )
        Text(
            med?.let { "中位 " + String.format(java.util.Locale.US, "%.2f", it) } ?: "中位 —",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.width(66.dp),
        )
    }
}

@Composable
private fun DerivedCard(bars: List<Bar>, barsError: String? = null, onRetry: (() -> Unit)? = null) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    OsCard(Modifier.fillMaxWidth()) {
        if (bars.isEmpty()) {
            when {
                barsError != null && gapKindOf(barsError) == GapKind.UNSUPPORTED -> CapabilityNote(
                    title = "该市场/该源不提供日线",
                    detail = "日线接口原话：$barsError。没有日线就算不出近20/60日、波动与回撤（显示 —，不是 0）；重试不会变。",
                    kind = CapabilityKind.MISSING,
                )
                barsError != null -> CapabilityNote(
                    title = "日线这次没取到",
                    detail = "日线接口失败：$barsError。衍生指标因此为空（不是 0）；点重试会重新拉一次。",
                    actionLabel = if (onRetry != null) "重试" else null,
                    onAction = onRetry,
                )
                else -> EmptyLine("日线接口成功返回，但一根日线都没有（不是 0）→ 无法计算衍生指标。")
            }
            return@OsCard
        }
        if (bars.size < 8) {
            EmptyLine(
                "日线样本不足（${bars.size} 根，至少需要 8 根）→ 无法计算年化波动与回撤；" +
                    "近 20 日需 21 根、近 60 日需 61 根。这是样本不足，不是 0。",
            )
            return@OsCard
        }
        // R10R-07（2026-12-22 性能实测）：这四个量只在 `bars` 变化时才可能变，原来在**组合期裸算**
        // —— 本页 3 秒刷新一次，等于每 3 秒把 120+ 根日线重扫 4 遍，还顺手建两个 60 元素 List。

        val last60 = remember(bars) { bars.takeLast(60) }
        val p20 = remember(bars) { pctOver(bars, 20) }
        val p60 = remember(bars) { pctOver(bars, 60) }
        val vol = remember(bars) { annualVolatility(bars, 60) }
        val dd = remember(bars) { maxDrawdown(last60) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCell("近 20 日", p20?.let { String.format(java.util.Locale.US, "%+.2f%%", it) } ?: "—", Modifier.weight(1f), colorFor(p20, pal))
            StatCell("近 60 日", p60?.let { String.format(java.util.Locale.US, "%+.2f%%", it) } ?: "—", Modifier.weight(1f), colorFor(p60, pal))
            StatCell("年化波动", vol?.let { String.format(java.util.Locale.US, "%.1f%%", it) } ?: "—", Modifier.weight(1f))
        StatCell("60 日回撤", dd?.let { String.format(java.util.Locale.US, "%.1f%%", it) } ?: "—", Modifier.weight(1f), if ((dd ?: 0.0) > 0) pal.down else Color.Unspecified)
        }
        val missingWindows = buildList {
            if (p20 == null) add("近 20 日")
            if (p60 == null) add("近 60 日")
        }
        if (missingWindows.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                "「${missingWindows.joinToString("、")}」显示 —：当前只有 ${bars.size} 根日线（近 20 日需 21 根、近 60 日需 61 根）。这是样本不足，不是 0。",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                lineHeight = 15.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        // 没有近 60 日收益就不染涨跌色：不能拿 null→0 冒充「持平/上涨」。
        val trendColor = when {
            p60 == null -> pal.flat
            p60 >= 0 -> pal.up
            else -> pal.down
        }
        Sparkline(
            values = remember(last60) { last60.map { it.close } },
            lineColor = trendColor,
            fillColor = trendColor.copy(alpha = 0.12f),
            modifier = Modifier.fillMaxWidth().height(56.dp),
            baselineAsFirst = true,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "收盘价近 60 个交易日 · 样本 ${bars.size} 根日线",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
    }
}

@Composable
private fun colorFor(v: Double?, pal: StockPalette): Color =
    when {
        v == null -> Color.Unspecified
        v > 0.0001 -> pal.up
        v < -0.0001 -> pal.down
        else -> pal.flat
    }

@Composable
private fun MissingCard(title: String, fields: List<String>, why: String) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    OsCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = cs.onSurface, modifier = Modifier.weight(1f))
            Tag("未接入", pal.flat)
        }
        Spacer(Modifier.height(10.dp))
        fields.forEachIndexed { i, f ->
            if (i > 0) Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(f, style = MaterialTheme.typography.bodySmall, color = cs.onSurface, modifier = Modifier.weight(1f))
                Text("该数据源未提供", style = MaterialTheme.typography.labelSmall, color = pal.flat)
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
        }
        Spacer(Modifier.height(10.dp))
        Text(why, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, lineHeight = 16.sp)
    }
}


@Composable
private fun financialsNotice(
    report: FinancialReport?,
    error: String?,
    loaded: Boolean,
    onRetry: () -> Unit,
    // 两张卡（财务摘要 / 财报分析）共用这个块，但「重试」只画一次 —— 两个一样的按钮

    showAction: Boolean = true,
): Boolean {
    val cs = MaterialTheme.colorScheme
    // ① 加载中：不解释原因，先给骨架 + 一句进度说明
    if (!loaded && report == null) {
        Text("正在读取财报…", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        repeat(3) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(13.dp)
                    .clip(OsShapes.badge)
                    .background(cs.surfaceContainerHigh),
            )
            Spacer(Modifier.height(8.dp))
        }
        return true
    }
    if (report != null && !report.isEmpty) return false

    val noFinancialsMarket = error != null && error.contains("暂不提供财报")
    if (noFinancialsMarket) {
        EmptyLine("该市场暂不提供财报（指数、部分期货没有利润表）")
        return true
    }

    // 但契约默认实现会把内部方法名直接抛出来（"financials() not supported"），

    // A-010：与缺口汇总共用同一个翻译函数，避免"同一件事两句话"
    val msg = humanizeFundamentalErr(error)
    Text(
        if (showAction) "财报接口失败：$msg" else "同上：$msg",
        style = MaterialTheme.typography.bodySmall,
        color = Pal.current.flat,
        lineHeight = 19.sp,
    )
    if (!showAction) return true
    Spacer(Modifier.height(10.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .clip(OsShapes.control)
                .background(Pal.current.accent.copy(alpha = 0.12f).compositeOver(cs.surface))
                .pressScale()
                .clickable(onClick = onRetry)
                .padding(horizontal = 14.dp, vertical = 7.dp),
        ) {
            Text("重试", style = MaterialTheme.typography.labelLarge, color = Pal.current.accent)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            "接口失败与「该市场没有财报」是两件事，重试通常能恢复。",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
    }
    return true
}

@Composable
private fun EmptyLine(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        lineHeight = 19.sp,
    )
}


@Composable
private fun ErrorState(message: String, onRetry: () -> Unit, onBack: () -> Unit) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Icon(Icons.Outlined.QueryStats, null, tint = cs.onSurfaceVariant, modifier = Modifier.width(40.dp))
            Spacer(Modifier.height(10.dp))
            Text("指标拉取失败", style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
            Spacer(Modifier.height(6.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {

                OsButton("重试", onClick = onRetry, style = OsButtonStyle.Filled)
                OsButton("返回", onClick = onBack, style = OsButtonStyle.Tonal)
            }
        }
    }
}


// ── 财务摘要 / 财报分析 ────────────────────────────────────────────────
// 数据来自 `MarketRepository.financials()`（东财 F10：A 股 RPT_LICO_FN_CPD + 资产负债表 +
// 现金流量表；港股 RPT_HKF10_FN_MAININDICATOR；美股 long table 透视）。
// 纪律：null 一律显示「—」，绝不填 0 —— 亏损公司的净利是负数、无债务公司负债率是 0，
// 用 0 冒充"未披露"会让这张表彻底不可信。

private fun yi(v: Double?): String = if (v == null) "—" else String.format(java.util.Locale.US, "%.2f", v / 1e8)

private fun pctOr(v: Double?): String = if (v == null) "—" else String.format(java.util.Locale.US, "%.2f%%", v)

private fun epsOr(v: Double?): String = if (v == null) "—" else String.format(java.util.Locale.US, "%.2f", v)

/** 报告期 "2026-09-30" → "26Q3"；港美股可能是 "2025Q3" 原样返回。 */
private fun periodShort(period: String): String {
    val parts = period.split("-")
    if (parts.size < 3) return period
    val y = parts[0].takeLast(2)
    val q = when (parts[1]) {
        "03" -> "Q1"
        "06" -> "Q2"
        "09" -> "Q3"
        "12" -> "Q4"
        else -> parts[1]
    }
    return y + q
}

/** 找去年同一报告期（同月同日），用来算同比。 */
private fun samePeriodLastYear(rows: List<FinancialRow>, row: FinancialRow): FinancialRow? {
    val p = row.period.split("-")
    if (p.size < 3) return null
    val lastYear = (p[0].toIntOrNull() ?: return null) - 1
    val key = "%d-%s-%s".format(lastYear, p[1], p[2])
    return rows.firstOrNull { it.period == key }
}

/**
 * 单季营收：这张表每一行都是**累计口径**（三季报 = 1-9 月累计），所以"环比"必须先把累计
 * 还原成单季：本期累计 − 同财年上一期累计；Q1 的累计本身就是单季（一季报没有更早的累计）。
 *
 * 为什么必须还原（m-2）：原来那句「环比（营收）」是 `yoy(最新累计, 上一期累计)`，
 * 等于拿"9 个月"除"6 个月"——永远 +50% 上下，跟景气度无关。
 * 拿不到同财年上一期（跨年、缺项、港美股报告期不连续）就返回 null，宁可印「—」并说明原因。
 */
internal fun singleQuarterRevenue(rows: List<FinancialRow>, idx: Int): Double? {
    val r = rows.getOrNull(idx) ?: return null
    val cur = r.revenue ?: return null
    val parts = r.period.split("-")
    val month = parts.getOrNull(1) ?: return null
    if (month == "03") return cur
    val prev = rows.getOrNull(idx + 1) ?: return null
    val prevV = prev.revenue ?: return null
    // 同财年才可减：跨年相减会把"年报 vs 三季报"混成单季，直接返回 null
    if (parts.getOrNull(0) != prev.period.split("-").getOrNull(0)) return null
    return cur - prevV
}

private fun yoy(cur: Double?, prev: Double?, unit: String = "元"): String {
    if (cur == null || prev == null) return "—"
    // 基期为负或 0 时百分比没有意义（-120% 这种数字比没有还糟），只给绝对变化
    if (prev <= 0.0) {
        val d = cur - prev
        // 单位不带币种会跨市场说谎：港美这条腿的原币是 HKD/USD（m-9 的同一类问题）。
        return (if (d >= 0) "+" else "−") + String.format(java.util.Locale.US, "%.2f亿%s", kotlin.math.abs(d) / 1e8, unit)
    }
    val v = (cur - prev) / prev * 100.0
    return (if (v >= 0) "+" else "") + String.format(java.util.Locale.US, "%.2f%%", v)
}

@Composable
private fun FinancialSummaryCard(
    report: FinancialReport?,
    error: String?,
    loaded: Boolean,
    onRetry: () -> Unit,
    /** 原币种（"元"/"HKD"/"USD"）。财报卡的金额单位是**原币**，硬写「亿元」会把港美说错（m-9）。 */
    unit: String = "元",
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    OsCard(Modifier.fillMaxWidth()) {
        if (financialsNotice(report, error, loaded, onRetry)) return@OsCard
        // 走到这里 report 一定非空且至少一期（financialsNotice 已兜住 null / 空表）
        val table = report ?: return@OsCard
        Text(
            "单位：亿$unit（营收 / 净利 / 现金流）、% （毛利率 / ROE / 负债率）、$unit（EPS）",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        // 列按"这份报表到底有没有这一项"决定：美股腿 `roe` 与 `ocf` 恒为 null（东财美股只有
        // 利润表/资产负债表长表，没有主要指标表与现金流量表），印一整列「—」等于把 8 个破折号

        val hasRevenue = table.rows.any { it.revenue != null }
        val hasNetProfit = table.rows.any { it.netProfit != null }
        val hasGross = table.rows.any { it.grossMargin != null }
        val showRoe = table.rows.any { it.roe != null }
        val showOcf = table.rows.any { it.ocf != null }
        val showDebt = table.rows.any { it.debtRatio != null }
        val showEps = table.rows.any { it.eps != null }
        val headCols = buildList {
            if (hasRevenue) add("营收")
            if (hasNetProfit) add("净利")
            if (hasGross) add("毛利率")
            if (showRoe) add("ROE")
        }
        // 表头
        Row(Modifier.fillMaxWidth()) {
            Text("报告期", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, modifier = Modifier.width(56.dp))
            headCols.forEachIndexed { i, h ->
                Text(
                    h,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        HorizontalDivider(color = cs.outlineVariant)
        table.rows.forEach { r ->
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    periodShort(r.period),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.width(56.dp),
                )
                if (hasRevenue) {
                    NumText(
                        yi(r.revenue),
                        if (r.revenue == null) cs.onSurfaceVariant else cs.onSurface,
                        12.sp, align = TextAlign.End, modifier = Modifier.weight(1f),
                    )
                }
                if (hasNetProfit) {
                    val np = r.netProfit
                    NumText(
                        yi(np),
                        // 缺值走中性色，不把 "—" 染成「盈利绿」。
                        when {
                            np == null -> cs.onSurfaceVariant
                            np >= 0 -> pal.up
                            else -> pal.down
                        },
                        12.sp,
                        align = TextAlign.End,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (hasGross) {
                    NumText(
                        pctOr(r.grossMargin),
                        if (r.grossMargin == null) cs.onSurfaceVariant else cs.onSurface,
                        12.sp, align = TextAlign.End, modifier = Modifier.weight(1f),
                    )
                }
                if (showRoe) {
                    NumText(
                        pctOr(r.roe),
                        if (r.roe == null) cs.onSurfaceVariant else cs.onSurface,
                        12.sp, align = TextAlign.End, modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        val visibleNullCells = table.rows.sumOf { r ->
            (if (hasRevenue && r.revenue == null) 1 else 0) +
                (if (hasNetProfit && r.netProfit == null) 1 else 0) +
                (if (hasGross && r.grossMargin == null) 1 else 0) +
                (if (showRoe && r.roe == null) 1 else 0)
        }
        if (visibleNullCells > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                "表内 $visibleNullCells 格显示 —：源未给该期该字段（未披露，不是 0）。",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                lineHeight = 15.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = cs.outlineVariant)
        Spacer(Modifier.height(8.dp))
        // 第二组：负债率 / EPS / 经营现金流（次要字段，小字）。同样只摆这份报表真有的项。
        table.latest?.let { l ->
            Row(Modifier.fillMaxWidth()) {
                if (showDebt) MiniStat("资产负债率", pctOr(l.debtRatio), Modifier.weight(1f))
                if (showEps) MiniStat("每股收益", epsOr(l.eps), Modifier.weight(1f))
                if (showOcf) MiniStat("经营现金流", yi(l.ocf), Modifier.weight(1f))
            }
        }
        val missingCols = buildList {
            if (!hasRevenue) add("营收")
            if (!hasNetProfit) add("净利")
            if (!hasGross) add("毛利率")
            if (!showRoe) add("ROE")
            if (!showDebt) add("资产负债率")
            if (!showEps) add("每股收益")
            if (!showOcf) add("经营现金流")
        }
        if (missingCols.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            CapabilityNote(
                title = "这份报表不提供 ${missingCols.joinToString("、")}",
                detail = "这些列在返回的各期里全为空，所以不摆空列（不是取数失败，也不是 0）。" +
                    "美股腿只有利润表与资产负债表长表，没有主要指标表（ROE）与现金流量表；港股与 A 股通常有。",
                compact = true,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "来源：${table.source} · 累计口径（一季报 / 中报 / 三季报 / 年报）",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
    }
}

@Composable
private fun MiniStat(label: String, value: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        NumText(value, if (value == "—") cs.onSurfaceVariant else cs.onSurface, 13.sp, FontWeight.Medium)
    }
}

@Composable
private fun FinancialAnalysisCard(
    report: FinancialReport?,
    error: String?,
    loaded: Boolean,
    onRetry: () -> Unit,
    /** 同 [FinancialSummaryCard]：金额的币种，不许硬写「亿」（m-9）。 */
    unit: String = "元",
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    OsCard(Modifier.fillMaxWidth()) {
        if (financialsNotice(report, error, loaded, onRetry, showAction = false)) return@OsCard
        val rows = report?.rows.orEmpty()
        if (rows.size < 2) {
            EmptyLine("需要至少两期财报才能做同比分析")
            return@OsCard
        }
        val latest = rows.first()
        val prevYear = samePeriodLastYear(rows, latest)
        val prevQuarter = rows.getOrNull(1)

        AnalysisRow(
            "营收同比",
            yoy(latest.revenue, prevYear?.revenue, unit),
            when {
                prevYear == null -> "缺去年同期"
                latest.revenue == null -> "缺本期营收"
                prevYear.revenue == null -> "缺去年同期营收"
                else -> "对比 ${periodShort(prevYear.period)}"
            },
        )
        AnalysisRow(
            "净利同比",
            yoy(latest.netProfit, prevYear?.netProfit, unit),
            when {
                prevYear == null -> "缺去年同期"
                latest.netProfit == null -> "缺本期净利"
                prevYear.netProfit == null -> "缺去年同期净利"
                else -> "对比 ${periodShort(prevYear.period)}"
            },
        )
        // 环比必须用**单季**：三季报累计 / 中报累计恒 ≈ +50%，那是口径不是增速（m-2）。
        val sqCur = singleQuarterRevenue(rows, 0)
        val sqPrev = singleQuarterRevenue(rows, 1)
        val qoq: Double? = if (sqCur != null && sqPrev != null && sqPrev != 0.0) {
            (sqCur - sqPrev) / kotlin.math.abs(sqPrev) * 100.0
        } else null
        AnalysisRow(
            "环比（营收）",
            if (qoq == null) "—" else formatPct(qoq),
            when {
                qoq != null -> "单季口径：${periodShort(latest.period)} vs ${periodShort(rows[1].period)}（累计已还原单季）"
                sqPrev == null -> "缺同财年上期累计，算不出单季环比（不拿两期累计值相除）"
                else -> "上期单季为 0，环比无意义"
            },
        )
        // 毛利率变化用百分点，不是百分比
        val gmDelta = if (latest.grossMargin != null && prevYear?.grossMargin != null) {
            val d = latest.grossMargin - prevYear.grossMargin
            (if (d >= 0) "+" else "") + String.format(java.util.Locale.US, "%.2f pct", d)
        } else "—"
        AnalysisRow(
            "毛利率变化",
            gmDelta,
            when {
                gmDelta != "—" -> "同比百分点"
                latest.grossMargin == null -> "缺本期毛利率"
                else -> "缺去年同期毛利率"
            },
        )

        // 现金流含金量：经营现金流 / 净利润
        val ocf = latest.ocf
        val profit = latest.netProfit
        val profitPositive = (profit ?: 0.0) > 0
        val qualityRatio: Double? = if (ocf != null && profitPositive) ocf / (profit ?: 0.0) else null
        val quality: String = qualityRatio?.let { String.format(java.util.Locale.US, "%.2fx", it) } ?: "—"
        AnalysisRow(
            "现金流 / 净利",
            quality,
            when {
                qualityRatio != null -> "≥1x 说明利润有现金支撑"
                ocf == null -> "缺本期经营现金流"
                profit == null -> "缺本期净利润"
                profit <= 0.0 -> "净利非正，比率无意义"
                else -> "无法计算"
            },
        )

        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = cs.outlineVariant)
        Spacer(Modifier.height(8.dp))
        Text(
            buildString {
                append("${periodShort(latest.period)}：")
                append("营收 ${yi(latest.revenue)} 亿$unit、净利 ${yi(latest.netProfit)} 亿$unit")
                latest.grossMargin?.let { append("，毛利率 ${pctOr(it)}") }
                latest.roe?.let { append("，ROE ${pctOr(it)}") }
                append("。")
                qualityRatio?.let {
                    append(
                        if (it >= 1.0) "经营现金流覆盖净利润，利润含金量较高。"
                        else "经营现金流低于净利润，需留意应收与存货占用。"
                    )
                }
                if (latest.debtRatio != null) {
                    append(if (latest.debtRatio > 70) "负债率 ${pctOr(latest.debtRatio)}，杠杆偏高。" else "负债率 ${pctOr(latest.debtRatio)}，结构稳健。")
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurface,
            lineHeight = 19.sp,
        )
    }
}


@Composable
private fun AnalysisRow(label: String, value: String, hint: String) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    val negative = value.startsWith("−") || value.startsWith("-")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fs = LocalDensity.current.fontScale
        val cramped = (maxWidth.value / kotlin.math.max(1f, fs)) < 300f
        if (cramped) {
            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = MaterialTheme.typography.bodySmall, color = cs.onSurface, modifier = Modifier.weight(1f))
                    NumText(
                        value,
                        if (value == "—") cs.onSurfaceVariant else if (negative) pal.down else pal.up,
                        13.sp,
                        FontWeight.Medium,
                        align = TextAlign.End,
                    )
                }
                Text(hint, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 2, lineHeight = 15.sp)
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.bodySmall, color = cs.onSurface, modifier = Modifier.width(88.dp))
                NumText(
                    value,
                    if (value == "—") cs.onSurfaceVariant else if (negative) pal.down else pal.up,
                    13.sp,
                    FontWeight.Medium,
                    modifier = Modifier.width(92.dp),
                    align = TextAlign.Start,
                )
                Spacer(Modifier.width(10.dp))
                Text(hint, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

// ─── 分红记录 / 个股异动原因（2026-11-29 新接线）─────────────────────────────────────────

/**
 * 分红记录卡。
 *
 * 三种"空"必须分开说（`DividendList.known` 就是为这个设计的）：
 *  · `known=false` → 源侧说得清原因（价格指数 / 没有已实施记录），**不给重试**；
 *  · `Err` → 这次没取到，给重试；
 *  · 有行 → 每期一行：期间 + 方案原文 + 除权日。
 *
 * 方案原文（`planText`）优先，`cashPerShare` 只在能无歧义解析时才有值（`Model.kt` 的口径），
 * 所以这里**不自己乘/除**，直接显示源的那句话。
 */
@Composable
private fun DividendCard(
    list: com.ceres.data.DividendList?,
    error: String?,
    loaded: Boolean,
    secid: String,
) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth()) {
        when {
            !loaded && list == null -> EmptyLine("正在取分红记录…")
            error != null && list == null -> EmptyLine(
                if (gapKindOf(error) == GapKind.UNSUPPORTED) "该源不提供分红记录：$error（不是没有分红）"
                else "分红记录这次没取到：$error（可点上方重试重新拉取）",
            )
            list == null -> EmptyLine("分红记录这次没取到（接口未返回结果，不是没有分红）")
            list.rows.isEmpty() -> EmptyLine(
                list.note.ifBlank {
                    // known=false 却没 note 不该发生；留一句兜底也不编"没分红"
                    "源没有给出已实施的分红记录"
                }
            )
            else -> list.rows.forEachIndexed { idx, r ->
                if (idx > 0) {
                    Spacer(Modifier.height(9.dp))
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
                    Spacer(Modifier.height(9.dp))
                }
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                r.period.ifBlank { "期次未标注" },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = cs.onSurface,
                            )
                            if (r.status.isNotBlank()) {
                                Spacer(Modifier.width(6.dp))
                                Tag(r.status, pal.flat)
                            }
                        }
                        if (r.planText.isNotBlank()) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                r.planText,
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        // 可解析的每股派息才显示数（null = 方案里有多个数字，解析不出，不当 0）
                        val cash = r.cashPerShare
                        if (cash != null && cash > 0) {
                            NumText(
                                com.ceres.data.units.Units.fmtPrice(cash, com.ceres.data.units.SecurityKind.STOCK),
                                cs.onSurface, 12.sp, FontWeight.SemiBold,
                                align = TextAlign.End,
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            if (r.exDate.isNotBlank()) "除权 ${r.exDate}" else "除权日未标注",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (list != null && list.rows.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                buildString {
                    append("金额为每股派息（")
                    append(if (secid.startsWith("1.") || secid.startsWith("0.")) "人民币" else "原币")
                    append("）；派息日东财该表不提供，不猜。")
                },
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = cs.onSurfaceVariant.copy(alpha = 0.8f),
                lineHeight = 14.sp,
            )
        }
    }
}

/**
 * 个股异动原因卡。
 *
 * ⚠️ 这张卡的**空态措辞**是重点：2026-11-29 实测
 * `anomaly-analysis-stock`（按代码查）与 `anomaly-analysis-list`（含 `tag_codes=LIMIT_UP`）
 * 在非交易时段都回 `code=0 + item=[]`（`timestamp` 是请求时刻本身），也就是说
 * "当日数据暂不可用"（文档 `3002`）在服务端实现里退化成了**成功 + 空表**。
 * 所以我们**不能**把空表说成"这只票今天没有异动"——那是把源的缺数据说成事实。
 * 文案固定为"本轮没有返回当日异动记录"，并把时间口径（盘后/非交易日）写明。
 */
@Composable
private fun AnomalyCard(
    list: com.ceres.data.hithink.AnomalyList?,
    error: String?,
    loaded: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth()) {
        when {
            !loaded && list == null -> EmptyLine("正在取异动记录…")
            error != null && list == null -> EmptyLine(
                if (gapKindOf(error) == GapKind.UNSUPPORTED) "该源不提供个股异动原因：$error（不是没有异动）"
                else "异动原因这次没取到：$error",
            )
            list == null -> EmptyLine("异动原因这次没取到（接口未返回结果，不是没有异动）")
            list.rows.isEmpty() -> {
                EmptyLine(
                    if (list.notCn > 0) "该市场不提供个股异动原因：接口只覆盖沪深北（非沪深北被滤掉 ${list.notCn} 只，不是没有异动）"
                    else "本轮没有返回当日异动记录（该接口只覆盖当日、盘后与非交易日可能为空）",
                )
                if (list.note.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        list.note,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = cs.onSurfaceVariant.copy(alpha = 0.8f),
                        lineHeight = 14.sp,
                    )
                }
            }
            else -> list.rows.forEachIndexed { idx, a ->
                if (idx > 0) {
                    Spacer(Modifier.height(9.dp))
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
                    Spacer(Modifier.height(9.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(a.name.ifBlank { a.secid }, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    if (a.tag.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Tag(a.tag, pal.accent)
                    }
                }
                if (a.content.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        a.content,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        lineHeight = 15.sp,
                    )
                }
                if (a.keywords.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "关键词：" + a.keywords.joinToString("、"),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = cs.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                }
            }
        }
        // 覆盖口径必须写出来：超 50 只夹取、非沪深北被滤掉，都是"少了却不知道为什么"的来源
        val cov = list?.note
        if (!cov.isNullOrBlank() && list?.rows?.isNotEmpty() == true) {
            Spacer(Modifier.height(8.dp))
            Text(
                cov,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = cs.onSurfaceVariant.copy(alpha = 0.8f),
                lineHeight = 14.sp,
            )
        }
    }
}
