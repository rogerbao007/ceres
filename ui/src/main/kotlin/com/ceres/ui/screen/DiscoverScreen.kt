package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.NewsItem
import com.ceres.data.SearchHit
import com.ceres.ui.AppState
import com.ceres.ui.Markets
import com.ceres.ui.Route
import com.ceres.ui.analysis.NewsBrief
import com.ceres.ui.component.BackupTint
import com.ceres.ui.component.EdgeFade
import com.ceres.ui.component.EdgeSide
import com.ceres.ui.component.NumText
import com.ceres.ui.component.ScreenBackdrop
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.Tag
import com.ceres.ui.data.ExternalLinks
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.fadeSlideIn
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.component.PullRefreshHost

/**
 * 简报生成时刻的格式（`HH:mm`）。
 *
 * R10R-09：提成文件级常量。`SimpleDateFormat` 的构造要建 Calendar 与时区表，
 * 比 `format` 本身贵一个量级；原来它在组合期被 `new`（资讯卡每次组合一次）。
 * 只在主线程用，安全（与 `WatchlistScreen.FRESHNESS_FMT` / `AnalysisReportView.ReportClockFormat` 同做法）。
 */
private val BRIEF_CLOCK_FMT = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)


internal object DiscoverPreview {
    /** 热榜滚到第几项起（null = 从第一项开始，真机行为）。 */
    var hotFirstVisible: Int? = null
}

/** 发现 — concept heat, market news feed, and hot searches. Ceres's "dig into insights" tab. */
@Composable
fun DiscoverScreen(state: AppState) {
    val pal = Pal.current
    // 「重试」＝tick+1 让 key 变化；三块各自独立重试，不用整页刷新
    var retryTick by remember { mutableIntStateOf(0) }
    // 三块都带 error：接口失败时原来只是不渲染，页面看起来像"这个板块本来就没内容"，

    val (concepts, conceptsErr) =

        rememberDataWithRetry("concepts:${state.market}:$retryTick", emptyList(), DisplayPrefs.boardRefreshSeconds, dataset = com.ceres.data.perf.DayPolicy.Dataset.BOARDS) {
            state.repo.boards(BoardKind.CONCEPT)
        }
    // key 必须含 `state.market`（R4 C-15）：以前只有 `retryTick`，切市场后 key 不变 →
    // 直接复用上一个市场那份缓存，页面看起来"换了市场还是旧内容"。
    val (news, newsErr) = rememberDataWithRetry("news:${state.market}:$retryTick", emptyList(), 60, dataset = com.ceres.data.perf.DayPolicy.Dataset.NEWS) { state.repo.news() }
    // 热搜属于 HOT 数据集（10 分钟量级），此前没传 dataset → 按报价 3s 档轮询，
    // 一条 10 分钟才变一次的榜每 3 秒打一次网。2026-12-05 修。
    val (hot, hotErr) = rememberDataWithRetry(
        "hot:${state.market}:$retryTick", emptyList(), 60,
        dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
    ) { state.repo.hotSearch() }


    // （审计 P1-6 / P1-10 记的正是这个症状）。判断依据是"真的空"，不是"还没到"：
    // `retryTick` 已在 key 里，取数回来才重组，所以这里为空就是这一轮真没拿到。
    LaunchedEffect(retryTick, concepts.size, news.size) {
        val sym = com.ceres.data.MarketMode.fromKey(state.market)
        if (concepts.isEmpty()) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.SEARCH, sym, "boards", have = 0, why = "概念板块空",
            )
        }
        if (news.isEmpty()) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.NEWS, sym, "news", have = 0, why = "发现页资讯空",
            )
        }
    }


    // 第 1 页仍走上面那条 rememberDataWithRetry（保留 60s 刷新与失败重试），
    // 之后的页是**追加**语义：失败只影响这一次追加，不清空已有内容。
    var extraNews by remember(retryTick) { mutableStateOf(emptyList<com.ceres.data.NewsItem>()) }
    var nextPage by remember(retryTick) { mutableIntStateOf(2) }
    var loadingMore by remember(retryTick) { mutableStateOf(false) }
    var atEnd by remember(retryTick) { mutableStateOf(false) }
    var moreErr by remember(retryTick) { mutableStateOf<String?>(null) }
    val allNews = remember(news, extraNews) { news + extraNews }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()



    // 过期后页面若还开着由下面的定时器到点换一份；点「重新生成」任何时候都重跑；失败不影响下面的资讯列表。
    val briefOn = state.market == Markets.CN
    var brief by remember { mutableStateOf(NewsBrief.cachedFresh()) }
    var briefBusy by remember { mutableStateOf(false) }
    var briefErr by remember { mutableStateOf<String?>(null) }
    var briefNonce by remember { mutableIntStateOf(0) }
    var briefAgeTick by remember { mutableIntStateOf(0) }
    // 点 chip 只看该热词的原句（再点一次取消）；纯本地状态，不联网
    var briefSel by remember { mutableStateOf<String?>(null) }
    val briefPhaseKey = NewsBrief.phaseKey()
    // 组合期读（effect 体里读不被追踪；见 tools/pref_sync_check.py）
    val llmOnNow = DisplayPrefs.analysisUseLlm
    LaunchedEffect(briefOn, llmOnNow, state.market, briefPhaseKey, briefNonce, briefAgeTick) {
        if (!briefOn || !llmOnNow) {
            briefBusy = false
            briefErr = null
            return@LaunchedEffect
        }
        val hit = if (briefNonce == 0) NewsBrief.cachedFresh() else null
        if (hit != null) {
            brief = hit
            briefErr = null
            briefBusy = false
            return@LaunchedEffect
        }
        briefBusy = true
        briefErr = null
        // 自动路径走 ensureFresh：后台静默更新（MainActivity 的循环）刚生成完/正在生成时，
        // 这里不会再多发一次请求（同一把 genLock + 锁内复查新鲜度）；「重新生成」仍无条件跑。
        val out = if (briefNonce == 0) {
            NewsBrief.ensureFresh(
                repo = state.repo,
                atMs = System.currentTimeMillis(),
                seedNews = allNews,
                seedConcepts = concepts,
                seedHot = hot,
            )
        } else {
            NewsBrief.generate(
                repo = state.repo,
                atMs = System.currentTimeMillis(),
                seedNews = allNews,
                seedConcepts = concepts,
                seedHot = hot,
            )
        }
        briefBusy = false
        when {
            out == null -> {
                // 别的调用者（后台静默更新）刚好把新鲜简报生成好了：直接用它
                val freshNow = NewsBrief.cachedFresh()
                if (freshNow != null) {
                    brief = freshNow
                    briefErr = null
                } else {
                    briefErr = "生成失败"
                }
            }
            out.ok -> brief = out.stored
            // 模型失败但本地规则版已算好（热词/原句/大盘）：**照样显示**，并标明"模型未返回"
            out.text.isNotBlank() -> {
                brief = NewsBrief.Stored(
                    day = NewsBrief.todayKey(),
                    phase = out.phase,
                    text = out.text,
                    model = out.model.ifBlank { "本地规则版" },
                    at = out.at,
                    version = 2,
                    fallback = true,
                )
                briefErr = out.error ?: "模型未返回"
            }
            else -> briefErr = out.error ?: "生成失败"
        }
    }
    // 90 分钟到点自动换一份：只在页面还开着、且当前这份确实新鲜（剩余 > 0）时排一次定时；
    // 重新生成后 brief.at 变 → 上面的 key 变化 → 定时器按新时刻重排。
    LaunchedEffect(briefOn, DisplayPrefs.analysisUseLlm, brief?.at) {
        if (!briefOn || !llmOnNow) return@LaunchedEffect
        val remain = NewsBrief.freshRemainingMs(brief, System.currentTimeMillis())
        if (remain <= 0L) return@LaunchedEffect
        delay(remain + 1_000L)
        briefAgeTick++
    }
    val PAGE_SIZE = 20

    // 但更要命的是 `SwitchableRepository` 没转发 `newsPage`（见 MarketRouter.kt 的注释），
    // 于是第 2 页直接得到「该数据源不支持资讯翻页」，界面停在「更多资讯没取到」。
    // 真正的"到头"交给数据层：某页返回空列表即视为没有更早的资讯。
    val MAX_PAGES = 30
    // 到上限 ≠ 源没有更早的（2026-12-18 qshot-c C4）：UI 必须分两种说法。
    var capHit by remember { mutableStateOf(false) }
    val loadMore: () -> Unit = {
        if (!loadingMore && !atEnd && nextPage <= MAX_PAGES) {
            loadingMore = true
            moreErr = null
            scope.launch {
                when (val r = state.repo.newsPage(page = nextPage, limit = PAGE_SIZE)) {
                    is com.ceres.data.Result.Ok -> {
                        val fresh = r.value.filter { it.id.isNotBlank() && allNews.none { old -> old.id == it.id } }
                        if (r.value.isEmpty()) {
                            // 空列表 = 源没有更多了（契约），不是失败
                            atEnd = true
                        } else {
                            extraNews = extraNews + fresh
                            nextPage += 1
                            if (nextPage > MAX_PAGES) { atEnd = true; capHit = true }
                        }
                    }
                    is com.ceres.data.Result.Err -> moreErr = r.message
                }
                loadingMore = false
            }
        }
    }

    val needMore by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }
    // B 方案（tab 根常驻）下，隐藏的发现页不测量 → `needMore` 会停在离开时的值；
    // 不判活动态就会在后台一路翻到上限。组合期读 active（订阅切换），回页时 effect 重跑补上。
    val pageActive = com.ceres.ui.component.LocalPageGate.current?.active != false
    androidx.compose.runtime.LaunchedEffect(needMore, allNews.size, pageActive) {
        if (needMore && pageActive) loadMore()
    }

    // 下拉刷新（B-117）：发现页唯一刷新入口是 retryTick（key 变即重跑概念/资讯/热股），这里直接用它。
    PullRefreshHost(isRefreshing = false, onRefresh = { retryTick++ }, modifier = Modifier.fillMaxSize()) {
    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 92.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("发现", fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
                    Text(
                        "热点概念 · 市场资讯",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { state.push(Route.Search) }) {
                    Icon(Icons.Filled.Search, contentDescription = "搜索", modifier = Modifier.size(22.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        if (hot.isNotEmpty()) {
            item {
                // 横向滚动行的右缘渐隐：不加的话最后一个 chip 会被屏幕边「从字中间切掉」，
                // 看着像布局溢出（审计 P2）。渐隐既提示「还能滑」，又不切断字。
                // 外层必须 `fillMaxWidth`：`Box` 默认按内容自适应宽度，LazyRow 于是只量到
                // "屏幕内塞得下的那几项"的总宽 —— 右缘那层 28dp 渐隐贴在**内容末尾**而不是屏幕右缘，

                Box(Modifier.fillMaxWidth()) {
                // 末项加右内边距：否则第 4 个 chip 永远停在屏幕右缘、被从字中间切开（审计 P2）
                val listState = rememberLazyListState(
                    initialFirstVisibleItemIndex = DiscoverPreview.hotFirstVisible ?: 0,
                )
                LazyRow(
                    state = listState,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(end = 28.dp),
                ) {
                    itemsIndexed(hot, key = { _, h -> h.secid }) { index, h ->
                        Row(
                            Modifier
                                .fadeSlideIn(index, enabled = DisplayPrefs.motionLevel != "REDUCED")
                                .clip(OsShapes.pill)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .clickable { state.openSecurity(h.secid, h.name, hot.map { it.secid to it.name }) }
                                .padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // rank numeral: top three get the hot colours, the rest stay quiet
                            val rankColor = when (index) {
                                0 -> pal.up
                                1 -> Color(0xFFF0A03C)
                                2 -> Color(0xFFD8B24A)
                                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            }
                            // **序号不能用固定 width**：11sp 粗体的两位数（10–99）比 13dp 略宽，
                            // 会被挤成竖排两行（"1" 在上、"0" 在下），把整条 chip 撑高、

                            // 改 widthIn(min=)：一位数照旧对齐，两位数自己长宽，永远单行。
                            // 右对齐 + 固定最小宽：一位数「1」与两位数「10」的**名字起点**才会对齐
                            // （左对齐时 1 位数的名字会往左挪 6dp，整排看着参差）。
                            // 但右对齐只解决对齐，不解决间距 —— 两位数刚好占满 14dp，
                            // 名字会贴着数字（实测渲出「10海康威视」），所以末尾必须补一个 Spacer。
                            Text(
                                "${index + 1}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = rankColor,
                                maxLines = 1,
                                softWrap = false,
                                textAlign = TextAlign.End,
                                modifier = Modifier.widthIn(min = 14.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(h.name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                    }
                }
                // **左侧也要渐隐，但只在真的滚过去了之后**。
                // 截图里最左那条被硬切在屏幕边缘（"斗技""9 证通电子"只剩半个），
                // 因为热榜一滚动，左边就没有"第 1 项"了，而这里原来只画了右缘。
                // 判据用 firstVisibleItemIndex/offset 而不是"有没有内容"：没滚动时左边本来是页面边距，
                // 画渐变会凭空出现一块暗影。
                // R10R-08（2026-12-22 性能实测）：这行原来在**组合期**直接读滚动偏移 ⇒ 热榜每滚一帧
                // 就重组这一整块（SectionHeader + chips 行 + 两端渐隐），60 次/秒。
                // 用 `derivedStateOf` 把读取搬进快照观察：只有 false↔true 翻转时才重组一次。
                val scrolled by remember(listState) {
                    derivedStateOf {
                        listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
                    }
                }
                if (scrolled) {
                    EdgeFade(EdgeSide.Start, Modifier.align(Alignment.CenterStart))
                }
                EdgeFade(EdgeSide.End, Modifier.align(Alignment.CenterEnd))
                }
                Spacer(Modifier.height(18.dp))
            }
        }

        item {
            SectionHeader(
                "概念热度",

                trailing = {
                    Text(
                        "全部 ›",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        // 实测只有 33.8x16.0dp —— 全仓最小的可点件（触控探针 2026-12-01 抓出来的）。
                        // 补的是**内边距**不是字号：文字四周留出可点空白，视觉上仍是原来那个小标签

                        modifier = Modifier
                            .clickable { state.push(Route.Boards()) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                },
            )
            if (concepts.isEmpty()) {
                // 港美期货没有板块腿（`boards()` 恒 Err），「概念热度」这一块在这个市场
                // 结构上不存在 —— 旧写法落进 `LoadErrorRow`（失败态 + 重试），
                // 与真正的网络故障长得一样，而重试必然同样结果（2026-11-28 T1）。
                if (state.market != Markets.CN) {
                    com.ceres.ui.component.CapabilityNote(
                        title = "该市场没有概念板块",
                        detail = "概念/行业板块名单只有 A 股有免费源（东财）。" +
                            "港股、美股与期货这一块不提供概念热度；行情页的「板块」是按指数/ETF/品类算的代理涨跌。",
                        compact = true,
                    )
                } else if (conceptsErr != null) {
                    LoadErrorRow(conceptsErr, onRetry = { retryTick++ })
                } else {
                    Text(
                        "正在读取概念热度…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                concepts.take(2).chunked(2).forEachIndexed { row, pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEachIndexed { col, b ->
                            HeroBoardCard(b, Modifier.weight(1f).fadeSlideIn(row * 2 + col, enabled = DisplayPrefs.motionLevel != "REDUCED")) {
                                state.push(Route.Board(b.code, b.name))
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                concepts.drop(2).chunked(2).forEachIndexed { row, pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEachIndexed { col, b ->
                            // 小卡接在大卡后面继续数序号，入场顺延才自然
                            SmallBoardCard(b, Modifier.weight(1f).fadeSlideIn(2 + row * 2 + col, enabled = DisplayPrefs.motionLevel != "REDUCED")) {
                                state.push(Route.Board(b.code, b.name))
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }

        // r3m-01：热搜失败要挂在自己名下。以前 `hotErr` 只出现在「市场资讯」段的两个 else-if 里：

        // （最常见），热搜块整段不渲染、`hotErr` 无处显示 → 热榜静默消失，看起来像"今天没有热榜"。
        if (hot.isEmpty() && hotErr != null) {
            item {
                // 称谓与搜索页统一（`SearchScreen.kt` 用的就是「热门搜索」）；这块只有失败时才出标题，
                // 成功态是顶部 chip 行（无标题）。位置无法在不动布局的前提下合并，如实按"失败时给标题"记在报告（r5m-03）。
                SectionHeader("热门搜索")
                LoadErrorRow(hotErr, onRetry = { retryTick++ })
                Spacer(Modifier.height(20.dp))
            }
        }

        // ── AI 消息面分析：当日要闻 + 板块 + 榜单 + 热榜 → 一份 260 字以内的简报 ──
        item {
            SectionHeader("AI 消息面分析")
            val b = brief
            when {
                state.market != Markets.CN -> com.ceres.ui.component.CapabilityNote(
                    title = "AI 消息面分析仅支持 A 股",
                    detail = "新闻、板块与榜单数据都是 A 股口径；港股、美股与期货不提供该简报。",
                    compact = true,
                )
                !DisplayPrefs.analysisUseLlm -> com.ceres.ui.component.CapabilityNote(
                    title = "AI 消息面分析已关闭",
                    detail = "在「设置 → 大模型开关」里打开「大模型开关」后，这里会用当日要闻、板块与榜单生成一份热点简报。",
                    compact = true,
                )
                b != null -> OsCard(Modifier.fillMaxWidth(), padding = 14.dp, radius = 18.dp) {
                    Text(
                        b.text,
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 21.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Tag("AI 生成 · 仅供参考", pal.accent)
                        Spacer(Modifier.width(8.dp))
                        // R10R-09：原来每次组合都 new 一个 SimpleDateFormat（全仓 11 处 SDF 里唯一漏掉的）。
                        // `SimpleDateFormat` 构造要建 Calendar/时区表，比 format 本身贵一个量级；提成文件级常量。
                        val clock = remember(b.at) { BRIEF_CLOCK_FMT.format(java.util.Date(b.at)) }
                        Text(
                            listOf(clock + " 生成", b.model).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            if (briefBusy) "更新中…" else "重新生成",
                            style = MaterialTheme.typography.labelSmall,
                            color = pal.accent,
                            modifier = Modifier
                                .clickable(enabled = !briefBusy) { briefNonce++ }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                    if (b.fallback) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "模型未返回（" + (briefErr ?: "超时/限流") + "）。以上是本地规则版：热词、原句与大盘数字均来自本地计算，未经过模型改写。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (b.version == 1) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "旧版简报：下一次生成会补上大盘、热词与带热词的原句。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    BriefExtras(b, briefSel) { briefSel = if (briefSel == it) null else it }
                    if (briefErr != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "这次更新没成功：$briefErr（上面是上一次的简报）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                briefBusy -> OsCard(Modifier.fillMaxWidth(), padding = 14.dp, radius = 18.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "正在多源取数（东财/财联社/见闻/金十）并抓正文、提热词、算大盘，再让模型写简报…（首次约 60–120 秒；失败会给本地规则版）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                else -> OsCard(Modifier.fillMaxWidth(), padding = 14.dp, radius = 18.dp) {
                    Text(
                        "AI 消息面分析没生成：" + (briefErr ?: "正在准备…"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (briefErr != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "重试",
                            style = MaterialTheme.typography.labelMedium,
                            color = pal.accent,
                            modifier = Modifier
                                .clickable { briefNonce++ }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }

        item {
            // 「20 条」是 `repo.news()` 的默认上限，不是全市场只有 20 条 —— 加「最新」二字才不误导。
            SectionHeader(if (allNews.isEmpty()) "市场资讯" else "市场资讯 · 已加载 ${allNews.size} 条")
            // 资讯失败时给「原因 + 重试」小胶囊，而不是只剩一个标题（审计 P1-10）
            if (news.isEmpty() && newsErr != null) {
                LoadErrorRow(newsErr, onRetry = { retryTick++ })
                Spacer(Modifier.height(6.dp))
            }
        }

        itemsIndexed(allNews, key = { _, n -> n.id }) { i, n ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .fadeSlideIn(i.coerceAtMost(8), enabled = DisplayPrefs.motionLevel != "REDUCED")
                    .clickable {
                        state.push(
                            Route.News(
                                url = n.url,
                                title = n.title,
                                source = n.source,
                                time = n.time,
                                related = allNews.filter { it.id != n.id }.take(4),
                            ),
                        )
                    }
                    .padding(vertical = 14.dp),
            ) {
                Text(
                    n.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 20.sp,
                )
                if (n.summary.isNotBlank()) {
                    Spacer(Modifier.height(5.dp))
                    Text(
                        n.summary,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 16.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 发现页的 `mediaName` 是真媒体名（实测「中新经纬」「界面新闻」），有就印；
                    // 没有就只印时间，不拿聚合渠道名顶上（与个股资讯同一口径）。
                    if (n.source.isNotBlank()) {
                        Tag(n.source, pal.accent)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        n.time,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    )
                }
            }
            HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
        }

        // 尾部状态：必须写清"在加载 / 到头了 / 这次没取到"，否则翻到底一片空白像坏了。
        item {
            Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                when {
                    loadingMore -> Text(
                        "正在加载更多…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    moreErr != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "更多资讯没取到：" + moreErr.orEmpty().take(40),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "重试",
                            style = MaterialTheme.typography.labelMedium,
                            color = pal.accent,
                            modifier = Modifier.clickable { loadMore() },
                        )
                    }
                    atEnd -> Text(
                        if (capHit) "已到翻页上限（${MAX_PAGES * PAGE_SIZE} 条，更早的没再翻）"
                        else "已到最新（共 ${allNews.size} 条）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                    else -> Text(
                        // 翻页是滚到底触发，不是"下拉"（下拉在本页已绑刷新手势，UI 审计 UI-B-077）
                        "继续向下滚动，加载更早资讯",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun HeroBoardCard(b: Board, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pal = Pal.current
    val c = if (b.pct > 0) pal.up else if (b.pct < -0.001) pal.down else pal.flat
    // 涨跌底色交给 `ScreenBackdrop`（页面不许自己 `.background(`）：底色端点跟着 Pal 走，
    // 换肤/换涨跌色口径时自动一致，不会出现"渐变比卡片其它地方浅一档"。
    ScreenBackdrop(
        modifier = modifier
            // 原来写死 104dp + SpaceBetween，第三行「涨21 跌1」在字体偏大/文案偏长时会被
            // 卡片底边裁掉半截（审计 P1-1）。改成最小高度 + 内容自然撑开。
            .heightIn(min = 104.dp)
            .clickable { onClick() },
        tint = BackupTint.UpDown(b.pct),
        // 圆角交给组件裁：把 `.clip()` 留在调用方等于"谁忘了谁直 角"，而且 padding 一旦
        // 留在外层，底色就只在 padding 内侧铺（实测 hero 卡 7.178% 像素回退、圆角消失）。
        shape = OsShapes.group,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column {
                Text(b.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Spacer(Modifier.height(2.dp))
                NumText(String.format(java.util.Locale.US, "%+.2f%%", b.pct), c, 22.sp, FontWeight.Bold, align = androidx.compose.ui.text.style.TextAlign.Start)
            }
            Column {
                if (b.leaderName.isNotBlank()) {
                    Text(
                        "领涨 ${b.leaderName} ${String.format(java.util.Locale.US, "%+.2f%%", b.leaderPct)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    if (b.upCount + b.downCount > 0) "涨${b.upCount} 跌${b.downCount}" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
        }
    }
}

@Composable
private fun SmallBoardCard(b: Board, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pal = Pal.current
    val c = if (b.pct > 0) pal.up else if (b.pct < -0.001) pal.down else pal.flat
    OsCard(modifier, padding = 12.dp, radius = 16.dp, onClick = onClick) {
        Text(b.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            NumText(String.format(java.util.Locale.US, "%+.2f%%", b.pct), c, 15.sp, FontWeight.SemiBold, align = androidx.compose.ui.text.style.TextAlign.Start)
            // 新浪/东财的板块接口有一部分不给净流入，写 "净流入 0.0亿" 等于报假数
            if (b.netInflow != 0.0) {
                Spacer(Modifier.weight(1f))
                // 负数写成「净流出 9.8亿」：中文里「净流入 -9.8亿」要读两遍才反应过来（审计 P2）
                val inflow = b.netInflow / 1e8
                Text(
                    (if (inflow >= 0) "净流入 " else "净流出 ") + String.format(java.util.Locale.US, "%.1f亿", kotlin.math.abs(inflow)),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (inflow >= 0) com.ceres.ui.theme.Pal.current.up else com.ceres.ui.theme.Pal.current.down,
                    maxLines = 1,
                )
            } else if (b.leaderName.isNotBlank()) {
                Spacer(Modifier.weight(1f))
                Text(
                    b.leaderName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}


/**
 * 简报细节块（NEWS-BRIEF v2）：大盘行 / 热词 chips / 带热词的原句。
 *
 * **大盘行只用简报自己那一份 [NewsBrief.Stored.market]**（与正文同一 `atMs`）：页面不另取"更新鲜"的大盘，
 * 否则同屏会出现两个时间口径（lead 2026-12-21 裁决：要新的就点"重新生成"）。
 * 点 chip 只看该热词的原句（再点一次取消）；没有热词/原句（v1 旧格式）时整块不渲染，不占位。
 */
@Composable
private fun BriefExtras(b: NewsBrief.Stored, sel: String?, onSel: (String) -> Unit) {
    val pal = Pal.current
    val m = b.market
    if (m != null && m.rows.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        val pale = MaterialTheme.colorScheme.onSurfaceVariant
        Text(
            "大盘 · " + m.basis,
            style = MaterialTheme.typography.labelSmall,
            color = pale.copy(alpha = 0.75f),
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            m.rows.forEach { r ->
                val pct = r.dayPct
                Text(
                    r.name + " " + (if (pct == null) "—" else com.ceres.ui.analysis.NewsBriefMarket.pct(pct)),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (pct == null) pale else if (pct >= 0) pal.up else pal.down,
                    modifier = Modifier.padding(end = 12.dp),
                )
            }
        }
    }
    if (b.words.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(b.words) { w ->
                val on = sel == w.text
                // 底色交给组件（`Tag` 内部是 clip+background+padding），页面不许裸 `.background(`
                com.ceres.ui.component.Tag(
                    w.text + "·" + w.df,
                    if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    Modifier.clickable { onSel(w.text) },
                )
            }
        }
    }
    val list = if (sel != null) b.snippets.filter { it.word == sel } else b.snippets
    if (list.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        list.take(if (sel != null) 6 else 5).forEach { s ->
            Row(
                Modifier.fillMaxWidth().clickable {
                    if (s.url.isNotBlank()) ExternalLinks.open(s.url)
                }.padding(vertical = 3.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text("· ", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    s.text,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    (s.source.ifBlank { "?" }) + (if (s.time.isBlank()) "" else " " + s.time),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}
