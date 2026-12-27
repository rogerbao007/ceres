package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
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
import com.ceres.data.BoardKind
import com.ceres.data.Result
import com.ceres.ui.AppState
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.ProblemRow
import com.ceres.ui.component.classifyProblem
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes


@Composable
fun BoardPickerScreen(
    state: AppState,
    onPick: (Pair<String, String>) -> Unit,
    onDismiss: () -> Unit,
    initialKind: BoardKind = BoardKind.INDUSTRY,

    selectedCode: String? = null,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme

    var kind by remember { mutableStateOf(initialKind) }
    var group by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var limit by remember { mutableIntStateOf(PAGE) }

    // 大类：换 kind 重取；默认选第一个大类（顺序是数据层给的，错不了）
    val (groups, groupsErr) = rememberDataWithRetry<List<com.ceres.data.BoardGroup>>(
        "bp:groups:$kind", emptyList(),
    ) { state.repo.boardGroups(kind) }
    LaunchedEffect(kind, groups) {
        // 首帧不清：`groups` 还没到时不把 group 置空，否则会把外部传进来的初始大类抹掉
        if (groups.isNotEmpty() && groups.none { it.name == group }) group = groups.first().name
    }
    LaunchedEffect(kind) { limit = PAGE }

    val searching = query.trim().isNotEmpty()

    // 三档拼一起会出现同名 code 重复 → LazyColumn 的 key 冲突直接崩，所以 distinctBy。
    val (hits, hitsErr) = rememberDataWithRetry<List<Board>>(
        "bp:search:${query.trim()}",
        emptyList(),
    ) {
        if (query.trim().isEmpty()) Result.Ok(emptyList())
        else when (val r = state.repo.boardSearch(query.trim(), null)) {
            is Result.Ok -> Result.Ok(r.value.distinctBy { it.code })
            is Result.Err -> r
        }
    }

    // 分页列表：只在非搜索态请求
    val (page, pageErr) = rememberDataWithRetry<List<Board>>(
        "bp:page:$kind:${group ?: "-"}:$limit",
        emptyList(),
    ) {
        if (searching || group == null) Result.Ok(emptyList())
        else state.repo.boardPage(kind, group, 0, limit)
    }

    Column(modifier.fillMaxSize().background(cs.background)) {
        // 顶栏
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回分析页", tint = cs.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text("选择板块", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "行业 / 概念 / 地区 · 点一行即选中",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }

        // 搜索
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            singleLine = true,
            placeholder = { Text("搜板块名，如 半导体", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = cs.onSurfaceVariant) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            shape = OsShapes.control,
            textStyle = MaterialTheme.typography.bodyMedium,
        )

        if (!searching) {
            // kind 三档
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OsChip("行业", kind == BoardKind.INDUSTRY, onClick = { kind = BoardKind.INDUSTRY })
                OsChip("概念", kind == BoardKind.CONCEPT, onClick = { kind = BoardKind.CONCEPT })
                OsChip("地区", kind == BoardKind.REGION, onClick = { kind = BoardKind.REGION })
            }
            // 大类 chip 行（count==0 不渲染）
            when {
                groupsErr != null -> Box(Modifier.padding(horizontal = 12.dp)) {
                    ProblemRow(classifyProblem(groupsErr, "板块大类"))
                }
                groups.isEmpty() -> Text(
                    "正在取板块大类…",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                else -> Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    groups.filter { it.count > 0 }.forEach { g ->
                        OsChip(g.name, group == g.name, onClick = { group = g.name; limit = PAGE })
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))

        val rows = if (searching) hits else page
        val err = if (searching) hitsErr else pageErr

        when {
            err != null -> Box(Modifier.padding(horizontal = 12.dp)) {

                ProblemRow(classifyProblem(err, "板块列表"))
            }
            rows.isEmpty() -> Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
                // B-054：上面已用 ProblemRow 说"板块大类取不到"时，这里不能再写「正在取板块…」——

                //
                // A-028：三种"空"必须分开，而且每种都要给出口 —— 原实现一律一句

                // 也没有任何可点的下一步（只有返回）。
                Text(
                    when {
                        searching -> "没搜到板块「${query.trim()}」：这里搜的是板块名或板块代码，个股名搜不到板块"
                        groupsErr != null -> "板块列表也没取到（原因见上方；重试在失败行上）"
                        groups.isEmpty() -> "正在取板块大类…（取到后会在这里列出行业/概念/地区）"
                        // 大类已经取到、列表却空且没报错 = 源成功返回但这一档没有板块（成功但为空）
                        else -> "这个源对「${kindZh(kind)}」返回了空列表（成功但为空，不是失败）"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    lineHeight = 17.sp,
                )

                // ui-size-ok: 说明文字与出口 chip 之间的间距（与页内其它 6dp 同一档）
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (searching) {
                        OsChip("清空搜索", false, onClick = { query = "" })
                    } else if (groups.isEmpty()) {
                        // 大类都没回来：只能等自动刷新（页面会按刷新间隔重试），给一句时间承诺
                        Text(
                            "无需操作：列表会按刷新间隔自动重试",
                            style = MaterialTheme.typography.labelSmall,
                            color = pal.accent,
                        )
                    } else {
                        val other = BoardKind.entries.firstOrNull { it != kind }
                        if (other != null) OsChip("改看" + kindZh(other), false, onClick = { kind = other; limit = PAGE })
                    }
                }
            }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { it.code }) { b ->
                    PickerRow(
                        board = b,
                        selected = b.code == selectedCode,
                        onClick = { onPick(b.code to b.name) },
                    )
                }
                if (!searching) {
                    item(key = "bp-more") {
                        val full = rows.size >= limit
                        Row(
                            Modifier.fillMaxWidth()
                                .then(if (full) Modifier.clickable { limit += PAGE } else Modifier)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                if (full) "再加载 $PAGE 个" else "已全部加载（${rows.size} 个）",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (full) pal.accent else cs.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerRow(board: Board, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    board.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (selected) {
                    Spacer(Modifier.width(5.dp))
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = "已选中",
                        tint = pal.accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            if (board.upCount + board.downCount > 0) {
                Text(
                    "涨 ${board.upCount} · 跌 ${board.downCount}" + (
                        board.leaderName.takeIf { it.isNotBlank() }?.let { " · 领涨 $it" } ?: ""
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        Text(
            String.format(java.util.Locale.US, "%+.2f%%", board.pct),
            style = MaterialTheme.typography.titleSmall,
            color = when {
                board.pct > 0 -> pal.up
                board.pct < 0 -> pal.down
                else -> pal.flat
            },
        )
    }
}

private const val PAGE = 20

/** 板块档位的中文名（空态文案与"改看"按钮共用，避免两处各写一套）。 */
private fun kindZh(k: BoardKind): String = when (k) {
    BoardKind.INDUSTRY -> "行业"
    BoardKind.CONCEPT -> "概念"
    BoardKind.REGION -> "地区"
}
