package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Bar
import com.ceres.data.FlowSnapshot
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.ui.AppState
import androidx.compose.material3.minimumInteractiveComponentSize
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.quant.PoolItem
import com.ceres.ui.quant.PoolKind
import com.ceres.ui.quant.PoolDiag
import com.ceres.ui.quant.PoolRank
import com.ceres.ui.quant.PoolScore
import com.ceres.ui.quant.PoolStore
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.OsMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import com.ceres.ui.component.PullRefreshHost


@Composable
fun PoolScreen(
    state: AppState,
    initialKind: PoolKind = PoolKind.WATCH,
    /** 预览用：直接给一组 secid，跳过落盘的池子内容（生产恒 null）。 */
    previewSecids: List<String>? = null,
) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    var kind by remember { mutableStateOf(initialKind) }
    var tick by remember { mutableStateOf(0) }
    var rows by remember { mutableStateOf<List<PoolRow>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    // 键里带 `PoolStore.revision`：备份恢复后池子被外部改写，这一页必须重读（UI-B-120）。
    val items = remember(kind, tick, PoolStore.revision) {
        // 样张是按 tab 分桶的：`pools-next` 这个预览键专门用来截「明日池」那一屏，
        // 而 `previewSecids` 原来不分 tab 一律生效 —— 于是明日池 tab（计数写「0」）
        // 底下照样列出五只观察池的票，同一屏两处数字自相矛盾（2026-12-08 出图实测）。
        //
        // 但**不能直接把非 WATCH 的样张置空**（我第一版就这么改，结果观察池那侧的计数
        // 也一起变 0：tab 上的「观察池 N」是由 `PoolStore.count(WATCH)` 算的，
        // 与当前 tab 无关，置空会让"隔壁 tab 里本来有几只"也看不出来）。
        // 正确做法：两个 tab 各自的样例分开放，谁被选中就喂谁的；未选中的 tab 只保留计数展示。
        if (previewSecids != null && kind == PoolKind.WATCH) {
            previewSecids.mapIndexed { i, id ->
                PoolItem(
                    secid = id, name = "-", addedAtMs = 1_700_000_000_000L + i,
                    reason = if (i % 2 == 0) "回落 1.2% + 主力 7.4%" else "收盘结转 · 含交集",
                    lastHitMs = 1_700_000_000_000L + i, hitCount = 1,
                    intersectAtMs = if (i % 2 == 1) 1_700_000_000_000L else 0L,
                )
            }
        } else PoolStore.load(kind)
    }

    LaunchedEffect(kind, tick) {
        loading = true
        val secids = items.map { it.secid }
        val scored = if (secids.isEmpty()) emptyList() else loadRows(state, kind, secids, items)
        rows = sortRows(scored)
        loading = false
    }

    // 「刷新排序」必须**真的出网**：只把 tick 加一是重读缓存（`quotes()` 是 stale-while-revalidate

    // 顺序照自选页：先 `refreshPage` 作废整页前缀 → 再 `manualRefresh` 兜底 → **返回之后**才 bump tick。
    val poolScope = rememberCoroutineScope()

    Box(Modifier.fillMaxSize().background(cs.background)) {
        Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
            // 池子页的**唯一**强制刷新出口：refreshPage(QUANT 前缀) → manualRefresh 兜底 →
            // **返回之后**才 bump tick（照自选页的顺序，见 `WatchlistScreen.kt:178` 的注释）。
            // 抽成具名 lambda 是因为它有两个入口：标题栏的刷新按钮 + 下拉刷新（B-117）。
            val manualRefresh: () -> Unit = {
                com.ceres.ui.data.Haptics.click()
                poolScope.launch {
                    val ids = items.map { it.secid }
                    runCatching {
                        state.repo.refreshPage(
                            com.ceres.data.PageRequest(
                                caller = com.ceres.data.Caller.QUANT,
                                market = com.ceres.data.MarketMode.fromKey(state.market),
                                secids = ids,
                                urgency = com.ceres.data.Urgency.INTERACTIVE,
                                reason = "手动刷新池子排序",
                            ),
                        )
                        state.repo.manualRefresh(ids)
                    }
                    tick++
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { state.back() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = cs.onSurface)
                }
                Column(Modifier.weight(1f)) {
                    Text("池子", fontSize = 22.sp, fontWeight = FontWeight.W500, color = cs.onSurface)
                    Text(
                        if (loading) "正在用最新行情排序…" else "${rows.count { !it.score.missing }} 只可排序 · " +
                            "${rows.count { it.score.missing }} 只取不到行情",
                        fontSize = 11.sp,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(onClick = manualRefresh) {
                    Icon(Icons.Filled.Refresh, contentDescription = "刷新排序", tint = cs.onSurfaceVariant)
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 数量取自真实池子；预览里池子是样例，就用**当前选中 tab 的**列表长度，
                // 另一个 tab 如实记 0（样张只给观察池准备了标的，明日池确实空）。
                // 原来写 `rows.size` 是不分 tab 的：选中「明日池」时 rows 仍是观察池那五只，
                // 于是 tab 上写「明日池 5」而正文写「还没有标的」——同一屏两处打架
                // （2026-12-08 出图实测；我第一版把样张按 tab 置空后，观察池侧的计数
                //  也跟着变 0，因为看的是 rows 而不是该 tab 自己的数量）。
                val watchN = if (previewSecids == null) PoolStore.load(PoolKind.WATCH).size
                else if (kind == PoolKind.WATCH) rows.size else previewSecids.size
                val nextN = if (previewSecids == null) PoolStore.load(PoolKind.NEXT).size
                else if (kind == PoolKind.NEXT) rows.size else 0
                OsChip(PoolKind.WATCH.label + " $watchN", kind == PoolKind.WATCH) { kind = PoolKind.WATCH }
                OsChip(PoolKind.NEXT.label + " $nextN", kind == PoolKind.NEXT) { kind = PoolKind.NEXT }
            }

            // 先判 loading 再判空（UI 审计 UI-B-037，P0）：`rows` 初始是 emptyList，异步排序没回来时

            when (poolPlaceholder(loading, rows.size)) {
                PoolPlaceholder.LOADING -> LoadingPool(kind, count = items.size)
                PoolPlaceholder.EMPTY -> EmptyPool(
                    kind,
                    onGoQuant = { state.push(com.ceres.ui.Route.Quant(com.ceres.ui.quant.QuantMode.SHORT)) },
                    onGoWatch = { kind = PoolKind.WATCH },
                )
                PoolPlaceholder.ROWS -> Unit
            }
            if (!loading && rows.isNotEmpty()) {
                // 下拉刷新（B-117）：复用本页已有的 manualRefresh（refreshPage → manualRefresh → 返回后 bump tick）。
                PullRefreshHost(isRefreshing = false, onRefresh = manualRefresh, modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(rows, key = { it.item.secid }) { row ->
                        PoolRowCard(
                            row = row,
                            starred = state.watchlist.contains(row.item.secid),
                            pal = pal,
                            onToggleStar = { if (state.watchlist.contains(row.item.secid)) state.removeWatch(row.item.secid) else state.addWatch(row.item.secid) },
                            onRemove = { PoolStore.remove(kind, row.item.secid); tick++ },
                            onOpen = { state.openSecurity(row.item.secid, row.quote?.name ?: row.item.name, rows.map { it.item.secid to (it.quote?.name ?: it.item.name) }) },
                        )
                    }
                    item("foot") {
                        Text(
                            "排序只是提醒优先级，不构成买入建议。分数每次进页面按最新行情重算，不落盘。" +
                                "满分 ${PoolRank.SCORE_MAX}（资金 ${PoolRank.MAX_FUND} · 形态 ${PoolRank.MAX_SHAPE} · " +
                                "共振 ${PoolRank.MAX_RESONANCE} · 新鲜 ${PoolRank.MAX_FRESH} · 状态 ${PoolRank.MAX_STATE}）；" +
                                "共振要求「交集 + 资金净流入 + 量比 > 1」三条同时成立。" +
                                // r3q-10：行内分母写「N 可判」，这里必须解释它为什么小于 100，
                                // 否则同一屏「33 / 45 可判」与「满分 100」还是两套分母互不解释。
                                "行内的「可判上限」= 这只票「有依据」的维度之和（缺依据的维度不进分母，" +
                                "数据源不带时间戳时新鲜维仍然计入分子与分母）。",
                            fontSize = 10.sp,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp, bottom = 0.dp),
                        )

                        // 并行度取数据层的结论，UI 不自己算核数与上限。
                        Text(
                            PoolDiag.parallel().line,
                            fontSize = 10.sp,
                            color = cs.onSurfaceVariant.copy(alpha = 0.85f),
                            modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
                        )
                    }
                }
                }
            }
        }
    }
}

private data class PoolRow(val item: PoolItem, val quote: Quote?, val score: PoolScore)

private suspend fun loadRows(
    state: AppState,
    kind: PoolKind,
    secids: List<String>,
    items: List<PoolItem>,
): List<PoolRow> = withContext(Dispatchers.IO) {
    val quotes: Map<String, Quote> = (state.repo.quotes(secids) as? Result.Ok)?.value
        .orEmpty().associateBy { it.secid }
    // 逐笔与日线只补"取得到行情"的那几只，取不到的直接标 missing（不发起无意义的请求）
    val extra = coroutineScope {
        secids.map { id ->
            async {
                val flow = (state.repo.flowSnapshot(id) as? Result.Ok)?.value
                val bars = (state.repo.bars(id, 101, 40) as? Result.Ok)?.value
                Triple(id, flow, bars)
            }
        }.awaitAll()
    }.associateBy { it.first }
    val now = System.currentTimeMillis()
    items.map { it ->
        val q = quotes[it.secid]
        val flow = extra[it.secid]?.second
        val bars = extra[it.secid]?.third
        // 共振维（15 分）**已接**（1.9.39 起）：交集 + 资金净流入 + 量比 > 1 三元同时成立才给分。
        // 三条判据都来自已有字段，规则写在 `PoolRank.resonance` 的 KDoc 里；所以满分就是
        // `PoolRank.SCORE_MAX`（100），不存在「缺共振时 85」那个旧口径了。
        // 历史备注：早先这里写过"共振没接、满分要降 15"，那段随共振接入一并作废；
        // 若哪天又拿掉共振，必须同时改 SCORE_MAX / 页脚 / 探针三处，不许只改一处让数字对不上。
        val resonanceNow = q != null && PoolRank.resonance(q, flow, bars, it.hasIntersect)
        val score = PoolRank.score(q, flow, bars, it.hasIntersect, it.expired, resonanceNow, now)

        // 这一次就算"两条独立判据同时成立"。只写标记，不进自选、不自动删票。
        if (!it.hasIntersect && !score.missing && score.fund > 0 && score.shape >= 6) {
            PoolStore.markIntersect(kind, it.secid, now)
        }
        PoolRow(it, q, score)
    }
}

/** 排序：能算的按分数降序，取不到行情的排在后半段但**不显示 0 分**。 */
private fun sortRows(rows: List<PoolRow>): List<PoolRow> =
    rows.filterNot { it.score.missing }.sortedByDescending { it.score.total } +
        rows.filter { it.score.missing }

@Composable
private fun PoolRowCard(
    row: PoolRow,
    starred: Boolean,
    pal: StockPalette,
    onToggleStar: () -> Unit,
    onRemove: () -> Unit,
    onOpen: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val up = row.quote != null && row.quote.pct > 0.0
    val down = row.quote != null && row.quote.pct < 0.0
    // 卡片底必须走材质层（designscout live 审计 P0-3：这一页原来写死 surfaceContainerHigh，
    // 三档材质逐像素 0 差 = 材质开关在这一页等于不存在）。`OsCard` 内部按 MaterialLevel
    // 自己选 glassSurface 或纯色底，和自选/量化/设置三页同一套，别在这里手搓。
    OsCard(
        modifier = Modifier.fillMaxWidth(),
        padding = 12.dp,
        radius = 14.dp,
        onClick = onOpen,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 标题**不许**退化成「-」（UI 审计 UI-B-087）：报价取不到时原来把入池时存的名字

                    // 代码认票。规则：优先实时名 → 存的名字（且不是占位符）→ 代码 + 「名称未取到」。
                    val storeName = row.item.name.takeIf { it.isNotBlank() && it != "-" }
                    val title = row.quote?.name?.takeIf { it.isNotBlank() } ?: storeName ?: row.item.secid
                    Text(
                        title,
                        fontSize = 15.sp, fontWeight = FontWeight.Medium, color = cs.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (row.item.hasIntersect) {
                        Spacer(Modifier.width(6.dp))
                        Badge("交集", pal.accent)
                    }
                    if (row.item.expired) {
                        Spacer(Modifier.width(6.dp))
                        Badge("过期", Color(0xFF8A5A00))
                    }
                }
                Text(
                    // 理由串是**入池当时**记下的（`quant/Pools.kt` 的 `@param reason`），
                    // 与下方实时 notes（主力 X%）并排会被读成"当前状态"（UI 审计 UI-B-121）。
                    // 补一个时点，让两句话各自归属各自的时间。
                    "${row.item.secid.substringAfter('.')} · " +
                        (row.item.reason.ifBlank { "手动加入" }) +
                        (poolEntryStamp(row.item.addedAtMs)?.let { " · $it" } ?: ""),
                    fontSize = 11.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    if (row.score.missing || row.quote == null || !row.quote.hasPrice) "—" else "%.2f".format(row.quote.price),
                    fontSize = 15.sp, fontWeight = FontWeight.Medium,
                    color = when {
                        up -> pal.up; down -> pal.down; else -> cs.onSurface
                    },
                )
                Text(
                    if (row.quote == null) "取不到行情" else if (!row.quote.hasPrice) "—" else "%+.2f%%".format(row.quote.pct),
                    fontSize = 11.sp,
                    color = when {
                        up -> pal.up; down -> pal.down; else -> cs.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = onToggleStar, modifier = Modifier.size(36.dp)) {
                Icon(
                    if (starred) Icons.Filled.Star else Icons.Filled.StarBorder,
                    contentDescription = if (starred) "移出自选" else "加自选",
                    tint = if (starred) pal.accent else cs.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                // 缺项时补一个「N/5 项参与打分」：总分只由能算的项相加，缺的项既不加分也不扣分，

                when {
                    row.score.missing -> "不参与排序"
                    // 分数必须**带着满分一起读**：只写"分数 71"，读者会默认满分 100。
                    // 共振维已接（`PoolRank.resonance`：交集 + 资金净流入 + 量比 > 1），所以满分就是 SCORE_MAX。
                    // 分母用**可判上限**而不是理论满分：真实票的共振/新鲜/状态三维经常是 0
                    // （没进两池、行情无时间戳、没传板块联动），写「47 / 100」会让人以为很差，
                    // 其实 47 已经占可判上限的大半（联网实测见 `PoolScoreLiveProbe`）。
                    else -> {
                        val cap = row.score.reachable.coerceAtLeast(1)
                        if (cap < POOL_MAX_SCORE) {
                            "分数 ${row.score.total} / $cap 可判 · ${row.score.parts}/5 项"
                        } else {
                            "分数 ${row.score.total} / $POOL_MAX_SCORE · ${row.score.parts}/5 项"
                        }
                    }
                },
                fontSize = 12.sp, fontWeight = FontWeight.Medium,
                color = if (row.score.missing) cs.onSurfaceVariant else pal.accent,
            )
            Spacer(Modifier.weight(1f))
            Text(
                // 热区扩到 48dp（UI 审计 UI-B-049）
                "移除",
                fontSize = 11.sp, color = cs.onSurfaceVariant,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onRemove)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        // 理由**独占一行**（2026-11-28 T3）：原来它和「分数…」挤在同一行、`weight(1f)` 只剩
        // 整行宽度的三分之一，393dp 下 11sp 只够十来个字，最长那条理由必然被截在结论词前面
        // （designscout 360dp 实测：「距 20 日低点 10…」）。挪到单独一行后可用宽度是整张卡（约 361dp），
        // 3 行能装 ~100 字；再长就露「展开」，展开后是**往下顶**、不覆盖上面的分数与价格
        // （不是浮层、不占用分数的横向空间），所以"展开后不遮挡分数"成立。
        val reason = row.score.reasonText()
        var expanded by remember(row.item.secid, reason) { mutableStateOf(false) }
        var overflowed by remember(row.item.secid, reason) { mutableStateOf(false) }
        if (!row.score.missing) {
            Text(
                reason,
                fontSize = 11.sp, color = cs.onSurfaceVariant, lineHeight = 14.sp,
                maxLines = if (expanded) Int.MAX_VALUE else REASON_COLLAPSED_LINES,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> if (!expanded) overflowed = layout.hasVisualOverflow },
                modifier = Modifier.fillMaxWidth(),
            )
            if (overflowed || expanded) {
                Text(
                    if (expanded) "收起" else "展开",
                    fontSize = 11.sp, color = pal.accent,
                    modifier = Modifier
                        .clickable { expanded = !expanded }
                        .padding(top = 2.dp, bottom = 2.dp, end = 8.dp),
                )
            }
        }
    }
}

/**
 * 理由折叠时给几行。
 *
 * 3 行 ≈ 100 个字（393dp 宽、11sp 中文），刚好覆盖实测最长的一条
 * （「主力 x% + 5 分钟净流入 x + 买卖比 x + 站上 MA5/MA20 + 量比 x + 距 20 日低点 x% + 三元共振… + 新鲜… 」）；
 * 再多就把卡片撑得太高 —— 池子是"扫一眼排序"的页面，一条理由占半屏会把排序本身挤没。
 */
private const val REASON_COLLAPSED_LINES = 3

@Composable
private fun Badge(text: String, color: Color) {
    Text(
        text,
        fontSize = 9.sp,
        color = color,
        modifier = Modifier
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}


/**
 * 这一屏该显示哪种占位（纯函数，探针直接断言）。
 *
 * 顺序是有语义的：**loading 优先**。`rows` 初始 `emptyList()`、异步排序回来才填充，
 * 所以只判 `rows.isEmpty()` 会让"正在排序"被渲染成"还没有标的"（UI 审计 UI-B-037，P0）。
 * 为什么不做成 `if` 写在组合里：写在组合里就只能靠出图猜，而这是可判定的状态机。
 */
enum class PoolPlaceholder { LOADING, EMPTY, ROWS }

/**
 * 入池时点徽标（纯函数，探针可断言）：`入池于 MM-dd HH:mm`；时间戳 0 = 旧数据没记时点，返回 null。
 */
fun poolEntryStamp(addedAtMs: Long): String? {
    if (addedAtMs <= 0L) return null
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = addedAtMs }
    return String.format(
        java.util.Locale.US, "入池于 %02d-%02d %02d:%02d",
        cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH),
        cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE),
    )
}

fun poolPlaceholder(loading: Boolean, rowCount: Int): PoolPlaceholder = when {
    loading -> PoolPlaceholder.LOADING
    rowCount == 0 -> PoolPlaceholder.EMPTY
    else -> PoolPlaceholder.ROWS
}

@Composable
private fun LoadingPool(kind: PoolKind, count: Int) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 40.dp)) {
        SectionHeader("正在排序")
        Text(
            if (count == 0)
                "${kind.label}里还没有标的：进「量化 → 短线」，在结果行右下角点「加入观察池」放几只进来。"
            else
                "${kind.label}里有 $count 只，正在用最新行情打分排序（通常 1–3 秒）。" +
                    "分数要等排序完才出结果，所以这里先不显示未排序的行——不是没有数据。",
            fontSize = 12.sp,
            color = cs.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmptyPool(kind: PoolKind, onGoQuant: () -> Unit, onGoWatch: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    // 空态必须给出路（UI 审计 UI-A-031）：以前只有一段说明 + 下方 1800px 全黑，
    // 读者既不知道下一步做什么，也会读成"还没加载完"。
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 40.dp)) {
        SectionHeader("还没有标的")
        Text(
            if (kind == PoolKind.WATCH)
                "观察池是量化里的独立列表，不进自选。进「量化 → 短线」，在任意结果行右下角点「加入观察池」即可；同一只票重复加入只累加命中次数，不会出现第二条。交集命中的票会自动带「交集」标记。"
            else
                "明日池在收盘 15:05 之后从观察池结转（含交集标记的票），次日开盘前复核一次；观察池空着时明日池也会一直是空的。",
            fontSize = 12.sp,
            color = cs.onSurfaceVariant,
        )
        // ui-size-ok: 空态说明与出口按钮之间的间距（与页内其它卡间距 14dp 同档）
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (kind == PoolKind.NEXT) {
                OsButton(text = "去观察池看看", onClick = onGoWatch, style = OsButtonStyle.Tonal)
            }
            OsButton(
                text = if (kind == PoolKind.WATCH) "去量化加票" else "去量化加票",
                onClick = onGoQuant,
                style = OsButtonStyle.Filled,
            )
        }
    }
}

/**
 * 满分：五维上限相加（40+30+15+10+5 = 100）。
 *
 * 历史：共振维曾经未接入时这里是「100 − 15 = 85」，页脚要写「满分 100 · 共振 15 分未接入」。
 * 1.9.39 起共振由 `PoolRank.resonance`（交集 + 资金净流入 + 量比 > 1）真实计算，
 * 所以满分就是 100 —— 数字仍然算出来、不写死，改任何一维上限两处一起变。
 */
private val POOL_MAX_SCORE: Int = PoolRank.SCORE_MAX
