package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Board
import com.ceres.data.BoardGroup
import com.ceres.data.BoardKind
import com.ceres.data.Result
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.ProblemRow
import com.ceres.ui.component.classifyProblem
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics


@Composable
fun BoardsScreen(
    state: AppState,
    initialKind: String? = null,
    /** 初始搜索词：桌面预览没法打字，留一个只看得到"搜索结果长什么样"的入口。 */
    initialQuery: String? = null,
    /** 初始大类（桌面预览用）：直接定格"某一类的板块列表"那一层。 */
    initialGroup: String? = null,
    onBack: (() -> Unit)? = null,
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme

    var kind by remember {
        mutableStateOf(
            when (initialKind?.lowercase()) {
                "concept", "gn" -> BoardKind.CONCEPT
                "region", "dy" -> BoardKind.REGION
                else -> BoardKind.INDUSTRY
            },
        )
    }
    // 当前选中的大类；null = 停在大类总览（第一层）
    var group by remember { mutableStateOf<String?>(initialGroup) }
    var query by remember { mutableStateOf(initialQuery.orEmpty()) }
    var retryTick by remember { mutableIntStateOf(0) }
    // 分页用「已请求条数」而不是页码：数据层按 offset/limit 切页，但我们只关心"再多要 20 个"，
    // 用桶式累加（0..limit）能保证滚回顶部时不会缺行，也不会把已加载的丢掉。
    var limit by remember(kind, group) { mutableIntStateOf(PAGE) }

    val (groups, groupsErr) = rememberDataWithRetry<List<BoardGroup>>(
        "board-groups:$kind:$retryTick",
        emptyList(),
        DisplayPrefs.boardRefreshSeconds,
    ) { state.repo.boardGroups(kind) }

    val searching = query.trim().length >= 1
    // 去重：`boardSearch(null)` 会把三档拼在一起，同一个板块（如 `new_dzxx`）在行业与概念
    // 两份名单里都出现 → LazyColumn 的 key 冲突会直接崩（实测 IllegalArgumentException）。
    // r3m-03：这里以前用 `rememberDataWithRetry`（只回 value/error，**没有 loading**），
    // 于是"还没取回来"和"确实一个都没有"在界面上完全同形。换成三态版，只为拿到 `loading`。
    val searchState = com.ceres.ui.component.rememberDataState<List<Board>>(
        "board-search:$kind:${query.trim()}:$retryTick",
        emptyList(),
        DisplayPrefs.boardRefreshSeconds,
        // r5m-02：`rememberDataState` 的 dataset 默认是 **null** = "任何腿的脉冲都唤醒我"，
        // 于是搜索这块被全站任意一条数据腿的成功唤起重取。板块名单属于 BOARDS 档。
        dataset = com.ceres.data.perf.DayPolicy.Dataset.BOARDS,
    ) {


        if (query.trim().isEmpty()) Result.Ok(emptyList())
        else when (val r = state.repo.boardSearch(query.trim(), null)) {
            is Result.Ok -> Result.Ok(r.value.distinctBy { it.code })
            is Result.Err -> r
        }
    }
    val searchHits = searchState.value
    val searchErr = searchState.error

    val pageState = com.ceres.ui.component.rememberDataState<List<Board>>(
        "board-page:$kind:$group:$limit:$retryTick",
        emptyList(),
        DisplayPrefs.boardRefreshSeconds,
        // 同上（r5m-02）：分页也是板块数据，按 BOARDS 档节律取数，不被报价腿的脉冲牵着走。
        dataset = com.ceres.data.perf.DayPolicy.Dataset.BOARDS,
    ) {
        if (group == null) Result.Ok(emptyList())
        else state.repo.boardPage(kind, group, offset = 0, limit = limit)
    }
    // r3m-03：点「再加载 20 个」会把 `limit` 编进 key → 新 state 从空开始，已看到的 20 行**整屏消失**
    // 等下一次返回再长回来。这里保留上一次成功的那批，只在新数据到手时替换。
    var lastPage by remember(kind, group) { mutableStateOf(emptyList<Board>()) }
    LaunchedEffect(pageState.value) { if (pageState.value.isNotEmpty()) lastPage = pageState.value }
    val pageLoading = pageState.loading && pageState.value.isEmpty()
    val page = if (pageLoading) lastPage else pageState.value
    val pageErr = pageState.error

    // r3m-04：搜索是**三档全量**（下面 `boardSearch(query, null)`），标签也必须三档全量：
    // 以前只查当前档的 `groups`，站在「行业」档搜到概念板块时行上没有任何大类标签，
    // 读起来像"它不属于任何大类"。当前档用已取到的 `groups`，另外两档补取一次（不重复请求）。
    val (otherKindTops, _) = rememberDataWithRetry<List<BoardGroup>>(
        "board-groups-other:$kind:$retryTick",
        emptyList(),
        DisplayPrefs.boardRefreshSeconds,
        // r5m-02：不传 dataset 会落到默认 QUOTES（`MarketScreen.kt:1039`）—— 板块名单本该按
        // BOARDS 档轮询，却在报价降级时被压到 3s 地板，且**报价腿每成功一次就唤起重取**
        // （每次是全量板块表 ×2 请求）。板块数据与板块列表同属 BOARDS。
        dataset = com.ceres.data.perf.DayPolicy.Dataset.BOARDS,
    ) {
        val parts = ArrayList<BoardGroup>()
        for (k in BoardKind.entries) {
            if (k == kind) continue
            when (val r = state.repo.boardGroups(k)) {
                is Result.Ok -> parts.addAll(r.value)
                // 一档取不到不算整段失败：能标几个算几个。标签缺失只是少一条说明，
                // 不该让整页变成错误态（页面自己那份数据另有错误分支）。
                is Result.Err -> Unit
            }
        }
        Result.Ok(parts)
    }
    val allGroupTops = groups + otherKindTops

    // 切大类时退回总览：不然会出现"概念页里还显示着行业的大类名"。
    // 只在**真的换了档**时清（首帧不清）：`LaunchedEffect(kind)` 会连首次组合也跑一次，
    // 把预览键传进来的 `initialGroup` 直接抹掉（实拍：bs-list.png 与 bs-groups.png 字节相同）。
    var lastKind by remember { mutableStateOf(kind) }
    LaunchedEffect(kind) {
        if (kind != lastKind) {
            group = null
            lastKind = kind
        }
    }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (group != null && !searching) group = null else onBack?.invoke() ?: state.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = cs.onSurface)
            }
            Column(Modifier.weight(1f)) {
                // 抬头：加载中只写「板块」，有数字才写数字（§六 诚实边界）
                val head = when {
                    searching -> "板块搜索"
                    group != null -> group!!
                    groups.isNotEmpty() -> "板块"
                    else -> "板块"
                }
                Text(head, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                val sub = when {
                    // r3m-02：搜索失败/还没回来时，抬头原来照样写「共 0 只」——而正文同一屏在说
                    // "这一项当前取不到"，前半句被读成"确实没有这个板块"。量词也统一成「个」，
                    // 与下面「这一类共 N 个板块」「N 个大类 · 共 N 个板块」一致（r3m-02 附带）。
                    searching && searchErr != null -> "在全部板块里按名字找 · 取不到（不是 0 个）"
                    searching && searchState.loading -> "在全部板块里按名字找 · 正在读取…"
                    searching -> "在全部板块里按名字找 · 共 ${searchHits.size} 个板块"
                    // 缺≠0（2026-12-18 qshot-a 实测）：取不到时列表也是空，抬头若按长度算
                    // 就写成「这一类共 0 个板块」，而正文同一屏在说"这一项当前取不到"。
                    group != null && pageErr != null -> "这一类 —（取不到，不是 0 个）"
                    // r3m-03：翻页/切大类时先在"还没到"这一态停一下，别写成 0。
                    pageLoading -> "这一类 · 正在读取…"
                    group != null -> "这一类共 ${page.size} 个板块" + if (page.size >= limit) " · 已取前 $limit 个" else ""
                    groups.isNotEmpty() -> "${groups.count { it.count > 0 }} 个大类 · 共 ${groups.sumOf { it.count }} 个板块"
                    else -> ""
                }
                if (sub.isNotEmpty()) {
                    Text(sub, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                }
            }
        }

        // 港美期货**没有行业/概念/地区板块这条腿**（`boards()`/`boardGroups()`/`boardSearch()`
        // 在这三个市场恒 Err，见 `GlobalRepository`）。这一页在那些市场结构上不可能有内容 ——
        // 2026-11-28 港美期货专项 T1：旧写法落到下面的 `ProblemRow`，形态是"取数出错"，
        // 与真正的网络故障长得一样（虽然 `retryWorthwhile` 会因归类 CAPABILITY 而不画重试按钮）。
        // 能力差异就该用能力差异的形态说，也不搜、不列、不给任何一档。
        if (state.market != com.ceres.ui.Markets.CN) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp)) {
                com.ceres.ui.component.CapabilityNote(
                    title = "该市场没有行业板块",
                    detail = "板块（行业/概念/地区）与其成分股只有 A 股有免费数据源（东财行业板块）。" +
                        "港股、美股与期货这一页没有可列的内容；行情页上的「板块」是按指数/ETF/品类算的代理涨跌，" +
                        "不是行业分类。",
                    kind = com.ceres.ui.component.CapabilityKind.MISSING,
                )
            }
            return@Column
        }


        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            placeholder = { Text("搜板块名，如「半导体」「白酒」", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = cs.onSurfaceVariant) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Filled.Clear, contentDescription = "清空", tint = cs.onSurfaceVariant)
                    }
                }
            },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            shape = OsShapes.control,
        )

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                BoardKind.INDUSTRY to "行业",
                BoardKind.CONCEPT to "概念",
                BoardKind.REGION to "地区",
            ).forEach { (k, label) ->
                OsChip(label, selected = kind == k, onClick = { kind = k; query = "" })
            }
            Spacer(Modifier.width(12.dp))
        }

        val err = if (searching) searchErr else (groupsErr ?: pageErr)
        if (err != null) {
            ProblemRow(
                problem = classifyProblem(err, if (group != null) "该大类的板块" else "板块"),
                onRetry = { retryTick++ },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            return@Column
        }

        when {
            // ── 搜索模式：结果一律按名字列表，并标出它属于哪个大类（能一眼看出是不是「其他」里的）
            searching -> BoardList(
                boards = searchHits,
                // r3m-03：搜索还没回来时不能说"没搜到"，那是在替一次未完成的请求下结论。
                emptyHint = if (searchState.loading) {
                    "正在全部三档里找「${query.trim()}」…"
                } else {
                    "没搜到叫「${query.trim()}」的板块——试试更短的关键词，或切到其它档（行业/概念/地区）"
                },
                // r3m-04：标签查的是三档合并表，不是当前档
                groupOf = { code -> allGroupTops.firstOrNull { it.topCode == code }?.name },
                onOpen = { b -> state.push(Route.Board(b.code, b.name)) },
            )

            // ── 第一层：大类卡片
            group == null -> LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val visible = groups.filter { it.count > 0 }
                if (visible.isEmpty()) {
                    item {
                        Text(
                            if (groups.isEmpty()) "正在读取板块分类…" else "这一档没有板块",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 24.dp),
                        )
                    }
                }
                items(visible, key = { it.name }) { g ->
                    GroupCard(g) { group = g.name }
                }
            }

            // ── 第二层：某大类的板块列表（分页，滚到底再要 20 个）
            else -> BoardList(
                boards = page,

                emptyHint = if (pageLoading) "正在读取这一类的板块…" else "这一类暂时没有板块",
                groupOf = { _ -> null },
                onOpen = { b -> state.push(Route.Board(b.code, b.name)) },
                footer = {
                    // 只有"拿满了这一页"才可能还有下一批；否则说明到底了，不摇一个假按钮
                    if (page.size >= limit) {
                        LoadMoreRow("再加载 $PAGE 个") { limit += PAGE }
                    } else if (page.isNotEmpty()) {
                        Text(
                            "已全部加载（${page.size} 个）",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                        )
                    }
                },
            )
        }
    }
}

private const val PAGE = 20

/** 一个大类：名字 + 板块数 + 该类平均涨幅 + 该类涨幅第一的板块。 */
@Composable
private fun GroupCard(g: BoardGroup, onClick: () -> Unit) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    OsCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    g.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                // 平均涨幅：红涨绿跌（本主题 upIsRed 默认 true，颜色一律取 palette）
                Text(
                    com.ceres.ui.component.formatPct(g.avgPct),
                    style = MaterialTheme.typography.titleSmall,
                    color = when {
                        g.avgPct > 0.0001 -> pal.up
                        g.avgPct < -0.0001 -> pal.down
                        else -> pal.flat
                    },
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                buildString {
                    append("${g.count} 个板块")
                    if (g.topName.isNotBlank()) append(" · 领涨 ${g.topName}")
                },
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 板块行：名字 + 涨跌幅 + 领涨股。三处（搜索结果、某类列表）共用。 */
@Composable
private fun BoardList(
    boards: List<Board>,
    emptyHint: String,
    groupOf: (String) -> String?,
    onOpen: (Board) -> Unit,
    footer: (@Composable () -> Unit)? = null,
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
    ) {
        if (boards.isEmpty()) {
            item {
                Text(
                    emptyHint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        }
        items(boards, key = { it.code }) { b ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(b) }.padding(vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            b.name,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        val g = groupOf(b.code)
                        if (g != null) {
                            Spacer(Modifier.width(6.dp))

                            Text(
                                g,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = cs.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                        }
                    }
                    Text(
                        buildString {
                            if (b.upCount > 0 || b.downCount > 0) append("涨 ${b.upCount} · 跌 ${b.downCount}")
                            if (b.leaderName.isNotBlank()) {
                                if (isNotEmpty()) append(" · ")
                                append("领涨 ${b.leaderName} ${com.ceres.ui.component.formatPct(b.leaderPct)}")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    com.ceres.ui.component.formatPct(b.pct),
                    style = MaterialTheme.typography.titleSmall,
                    color = when {
                        b.pct > 0.0001 -> pal.up
                        b.pct < -0.0001 -> pal.down
                        else -> pal.flat
                    },
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
        }
        if (footer != null) item { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { footer() } }
    }
}

/** 分页的"再要一批"：整行可点，不是按钮，避免和上面的板块行抢视觉。 */
@Composable
private fun LoadMoreRow(text: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = cs.primary)
    }
}
