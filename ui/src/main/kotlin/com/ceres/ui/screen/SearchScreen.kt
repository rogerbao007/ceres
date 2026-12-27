package com.ceres.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.SearchHit
import com.ceres.data.getOrNull
import com.ceres.ui.AppState
import com.ceres.ui.Markets
import com.ceres.ui.Route
import com.ceres.ui.component.QuoteRow
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.Tag
import com.ceres.ui.component.rememberDataWithError
import com.ceres.ui.screen.LoadErrorRow
import com.ceres.ui.data.SearchPipeline
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.delay
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.marketHasCnOnly


@Composable
fun SearchScreen(state: AppState, initialQuery: String = "") {
    val pal = Pal.current
    var query by remember { mutableStateOf(initialQuery) }
    // 防抖后的关键词：只有它变化才发请求
    var debounced by remember { mutableStateOf(initialQuery.trim()) }
    var results by remember { mutableStateOf<List<SearchHit>>(emptyList()) }

    var costMs by remember { mutableStateOf(-1L) }
    var searching by remember { mutableStateOf(false) }

    // 搜索结果 → 目标页面。板块进板块详情（Route.Stock 只认个股 secid），其余进个股页。
    val hitPairs = results.map { it.secid to it.name }
    val openHit: (SearchHit) -> Unit = { h ->
        when (h.market) {
            "板块", "概念", "地域" -> state.push(Route.Board(h.code, h.name))
            // 场外基金（suggest 里是 `150.<code>`）+ 场内 LOF/ETF（`0.<code>`，SecurityTypeName 也写"基金"）：
            // 这些 secid 交给行情页只会得到"取不到"。基金有自己的模块（净值/区间收益/持仓），
            // 搜到基金就该进基金详情，而不是落进个股页显示一串 0。
            // 非 CN 市场没有基金页（Route.Fund 是 A 股基金）：入口即不可见，
            // 不靠 App 的 CnOnlyUnavailable 兜底（那是"点了才发现没有"，Lead 转来的跨文件请求）。
            "基金" -> if (marketHasCnOnly(state.market)) state.push(Route.Fund(h.code))
            else -> state.openSecurity(h.secid, h.name, hitPairs)
        }
    }

    // 失败态必须能显示出来（2026-12-16 夜间排查 night-a4 的 P0）：
    // 原来 `search()` 的 Err 被 `getOrNull() ?: emptyList()` 吞掉，失败时页面只剩「热门搜索」「我的自选」

    var retryTick by remember { mutableStateOf(0) }
    var searchErr by remember { mutableStateOf<String?>(null) }
    val (hot, hotErr) = rememberDataWithError("hot$retryTick", emptyList()) { state.repo.hotSearch() }
    // key 必须描述"自选池本身"（Lead m-2）：原来用 `state.watchlist.size`，增删各一只时总数不变 →
    // `rememberDataWithError` 的 remember/LaunchedEffect 都不重跑，闭包里冻结的还是旧 secids

    val recentKey = com.ceres.ui.quant.UiKeyRules.watchlistKey(state.watchlist.toList(), retryTick)
    val (recent, recentErr) = rememberDataWithError(recentKey, emptyList()) {
        state.repo.quotes(state.watchlist.toList())
    }

    // 300ms 防抖：拼音/英文连打时中间态（"m"、"mt"、"mtx"）不该各发一次请求
    LaunchedEffect(query) {
        val kw = query.trim()
        if (kw == debounced) return@LaunchedEffect
        if (kw.isEmpty()) {
            debounced = ""
            return@LaunchedEffect
        }
        delay(SearchPipeline.DEBOUNCE_MS)
        debounced = kw
    }

    LaunchedEffect(debounced, retryTick) {
        if (debounced.isEmpty()) {
            results = emptyList()
            searchErr = null
            costMs = -1L
            searching = false
            return@LaunchedEffect
        }
        searching = true
        val t0 = System.nanoTime()
        // 同一关键词的并发请求由 RepoCache single-flight 合并；多源并行在数据层

        // 期待的是 A 股里的苹果概念，不是 AAPL。scope 由数据层判定市场归属，UI 只传意图。
        val mode = when (state.market) {
            Markets.HK -> com.ceres.data.MarketMode.HK
            Markets.US -> com.ceres.data.MarketMode.US
            Markets.FUT -> com.ceres.data.MarketMode.FUT
            else -> com.ceres.data.MarketMode.CN
        }
        val r = state.repo.search(debounced, com.ceres.data.SearchScope.of(mode))
        costMs = (System.nanoTime() - t0) / 1_000_000
        when (r) {
            is com.ceres.data.Result.Ok -> {
                searchErr = null
                results = SearchPipeline.rank(debounced, r.value)
            }
            is com.ceres.data.Result.Err -> {
                // 保留 Err 原文：页面要能说"是数据面失败了"，而不是"没有匹配"
                searchErr = r.message
                results = emptyList()
            }
        }
        searching = false
    }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("股票名称 / 代码 / 拼音", style = MaterialTheme.typography.bodyMedium) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                shape = OsShapes.small,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {}),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = pal.accent,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
            )
        }

        if (query.isBlank()) {
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                if (hotErr != null) {
                    item { LoadErrorRow(hotErr!!, onRetry = { retryTick++ }, modifier = Modifier.padding(horizontal = 16.dp)) }
                }
                item {
                    SectionHeader("热门搜索")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        hot.take(3).forEach { h ->
                            Tag(h.name, pal.accent, Modifier)
                        }
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        hot.drop(3).take(3).forEach { h -> Tag(h.name, pal.accent) }
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(18.dp))
                }
                item { SectionHeader("我的自选") }
                if (recentErr != null && recent.isEmpty()) {
                    item { LoadErrorRow(recentErr!!, onRetry = { retryTick++ }, modifier = Modifier.padding(horizontal = 16.dp)) }
                }
                items(recent, key = { it.secid }) { q ->
                    QuoteRow(quote = q, showSpark = false, onClick = {
                        state.openSecurity(q.secid, q.name, recent.map { it.secid to it.name })
                    })
                    HorizontalDivider(
                        Modifier.padding(start = 16.dp),
                        thickness = 0.6.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                    )
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                item {
                    SectionHeader("搜索结果", trailing = {
                        Text(
                            if (searching) "搜索中…" else "${results.size} 条 · ${costMs}ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    })
                }
                if (searchErr != null) {
                    item {
                        LoadErrorRow(searchErr!!, onRetry = { retryTick++ }, modifier = Modifier.padding(horizontal = 0.dp))
                    }
                } else if (results.isEmpty() && !searching) {

                    // **真的搜到了、但没有匹配**时出现；失败走上一条 LoadErrorRow。
                    item {
                        Text(
                            "没有匹配「$debounced」的标的。可以试试代码前缀（如 600/300/920）或别名。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
                        )
                    }
                }
                items(results, key = { it.secid }) { h ->
                    Row(
                        Modifier
                            .fillMaxWidth()

                            // 「+加自选」按钮可点，行本身没挂 clickable（"我的自选"那段有，这里是漏的）。
                            // 顺手把整批结果当 siblings 传进去，点进去后左右边缘滑票才连贯。
                            .clickable { openHit(h) }
                            .padding(vertical = 11.dp)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(h.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "${h.code} · ${h.pinyin}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Tag(h.market, pal.accent)
                        Spacer(Modifier.width(10.dp))
                        IconButton(
                            onClick = { state.toggleWatch(h.secid) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Text(
                                if (state.isWatching(h.secid)) "已加" else "+加自选",
                                fontSize = 11.sp,
                                color = if (state.isWatching(h.secid)) MaterialTheme.colorScheme.onSurfaceVariant else pal.accent,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                }
            }
        }
    }
}
