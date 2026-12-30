package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Quote
import com.ceres.data.SearchHit
import com.ceres.data.MarketMode
import com.ceres.data.SearchScope
import com.ceres.data.status.SecurityStatusStore
import com.ceres.data.units.FastDouble
import com.ceres.ui.data.AlertCheck
import com.ceres.ui.data.SearchPipeline
import com.ceres.ui.Markets
import kotlinx.coroutines.delay
import com.ceres.ui.data.AlertNotify
import com.ceres.ui.AlertEngine
import com.ceres.ui.AlertEngine.EvalOutcome
import com.ceres.ui.AlertKind
import com.ceres.ui.LONG_TERM_DAYS
import com.ceres.ui.activeAlertCount
import com.ceres.ui.AppState
import com.ceres.ui.PriceAlert
import com.ceres.ui.component.NumText
import com.ceres.ui.component.NoticeBand
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.Tag
import com.ceres.ui.component.formatPrice
import com.ceres.ui.fmt1
import com.ceres.ui.fmt2
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.LocalOsDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.ceres.data.clock.MarketClock
import java.util.Calendar
import java.util.Locale
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsSpacing
import com.ceres.ui.theme.OsMetrics

/**
 * 预警页。
 *
 * 1.9.x 起这页自己负责"增删改"：以前「预警」按钮只是跳到这里看一眼写死的样例，
 * 既不能为某只票新建、也不能删，开关只改内存。现在：
 * - 右上「新建」、空态按钮、个股页「预警」三个入口都落到同一个编辑器（[AlertEditor]）；
 * - 每行有开关 + 删除，改动立刻写 [com.ceres.ui.AlertStorage]（进程重启还在）；
 * - 每次行情轮询到这里就跑一次 [AlertEngine.evaluate]，命中即写回"已触发"并停用该条
 *   （同一条一生只报一次，见 `AlertEngine` 的去重说明）。
 *
 * 这里做"本地判定 + 页面提示 + 系统通知"，两条通道共用同一套 [AlertEngine]：
 * - 前台：每次行情轮询判定命中 → `AlertNotify.notifyHit` 立即发（秒级）；
 * - 后台：`AlertCheckWorker`（`androidx.work`，15 分钟一次）在**另一个进程**里跑同一条链路，
 *   所以 App 被关掉也能收到（`CeresApp.onCreate` 负责注入存储与通知出口）。
 *
 * 能力边界必须如实写在界面上（顶部那行系统通知状态 + 页脚）：周期下限 15 分钟、需要联网、
 * 时段按各预警所属市场判（港美按交易所官方公告的假日表，表外年份退"周一~周五"）。
 * 不许把"系统会给"渲染成"一定有"。
 */
@Composable
fun AlertsScreen(
    state: AppState,
    /**
     * 判定用的市场时钟。默认就是 [MarketClock.now]——生产路径只有这一个来源；
     * 留参数是为了离屏截图/探针能构造"指定交易日+时刻"（周日在渲染机上没法验证盘中态）。
     */
    clock: () -> MarketClock.ClockNow = { MarketClock.now() },
) {
    val pal = Pal.current
    val secids = state.alerts.map { it.secid }.distinct()
    // 「重试」用：自增后重建轮询，立刻重新拉一次行情（不等下一个刷新周期）。
    var retryTick by remember { mutableIntStateOf(0) }
    // 「重试」必须**真的出网**：只 bump 一次 tick 重跑取数，命中的是 stale-while-revalidate 的
    // 同一份陈旧快照（`quotes()` 是热路径）—— 同屏还写着"陈旧价格不参与判定"，于是这块
    // 在需要拒绝脏值的屏幕上，重试拿回的还是脏值（2026-12-11 接线审计）。
    val retryScope = rememberCoroutineScope()
    val (quotes, quoteError, batch) = rememberAlertQuotes(state, secids, retryTick)
    val byId = remember(quotes) { quotes.associateBy { it.secid } }
    // 证据变化只更新行标记，切勿因复牌事件重放上一次报价。即使价格相同也按成功轮次重新判定。
    val revision by SecurityStatusStore.revision.collectAsState()
    val statusDay = clock().date
    val evidence = remember(secids, statusDay, revision, batch) {
        secids.associateWith { id ->
            SecurityStatusStore.lookup(id, statusDay) to SecurityStatusStore.lookupRisk(id, statusDay)
        }
    }
    val editorQuotes = remember(byId, evidence, statusDay) {
        byId.filter { (id, q) -> !q.stale && AlertEngine.blockedReason(q, evidence[id]?.first, statusDay) == null }
    }

    // 编辑器的三种打开方式：手动点「新建」/ 空态按钮 / 个股页带过来的目标。
    var editor by remember { mutableStateOf<EditorSeed?>(null) }
    // **编辑器已经开着**时又收到一个目标（通知栏点了另一条消息 / 个股页再点一次「预警」）：


    // （[retargetDecision]）。
    var pendingEditor by remember { mutableStateOf<EditorSeed?>(null) }
    // 预览用：`alerts-new` / `alert-new` 的样张必须直接停在"新建预警"弹窗上，否则出图
    // 永远只拍到列表页，弹窗里的搜索框没人能核校（旧样张就是这么漏的）。
    LaunchedEffect(Unit) {
        if (AlertEditorPreview.open && editor == null) editor = EditorSeed.blank(emptyMap())
    }
    var lastFired by remember { mutableStateOf(0) }
    // 本轮判定的完整结果（含降级说明）。默认值是"还没判过"。
    var outcome by remember { mutableStateOf(AlertEngine.EvalOutcome()) }
    // 「上次真正判定过」的时间：降级轮次虽然也调了 evaluate，但一只报价都没比过，
    // 不能算"判定过"——否则页面会显示"上次判定 13:57（0 只报价）"，自相矛盾。
    var lastJudgedAt by remember { mutableStateOf(0L) }
    // 系统通知：`permitted` 不是 Compose 状态（在 ::app 里读系统权限），
    // 所以用一个 tick 在「点过去授权」「判定过一轮」时重新读，别的地方不轮询权限。
    var permTick by remember { mutableStateOf(0) }
    // 系统权限框的结果由 `MainActivity.onRequestPermissionsResult` 从宿主侧回调回来

    // 那行字不会变 —— 只有下一次行情判定才刷新，看起来就像授权失败了。
    DisposableEffect(Unit) {
        AlertNotify.onPermissionChange = { permTick++ }
        onDispose { AlertNotify.onPermissionChange = null }
    }

    // 个股页点「预警」/ 通知栏点进来：state.pendingAlertTarget 有值就自动摊开编辑器（默认阈值 = 现价）。
    // 编辑器没开着 → 直接摊开；已经开着 → 交给编辑器的换标的通道（同标的不重置、改过要确认）。
    LaunchedEffect(state.pendingAlertTarget) {
        val target = state.pendingAlertTarget ?: return@LaunchedEffect
        AlertCheck.awaitStatusRestore()
        state.pendingAlertTarget = null
        // 外部只传了裸价格，不能拿它证明复牌后已经成交。
        val day = clock().date
        val status = SecurityStatusStore.lookup(target.first, day)
        val q = byId[target.first]
        val price = when {
            AlertEngine.blockedReason(q, status, day) != null || q?.stale == true -> 0.0
            q != null -> q.price
            else -> target.third.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        }
        val seed = EditorSeed(target.first, target.second, price)
        if (editor == null) editor = seed else pendingEditor = seed
    }

    // 判定：随行情轮询走一圈。命中就把 firedAt 写回（进存储），并提示条数。
    // 用 evaluateEx 而不是 evaluate：需要知道"这轮到底判没判"——整批报价都陈旧时

    LaunchedEffect(quotes, batch) {
        if (quotes.isEmpty() || state.alerts.isEmpty()) return@LaunchedEffect
        AlertCheck.awaitStatusRestore()
        // 时间一律取市场时钟（Asia/Shanghai），不看设备时区：

        val now = clock()
        // 按每条预警自己所属市场的时段闸门判（1-6）：美股盘中按 A 股口径是已收盘，
        // 统一用 A 股时钟会让美股预警在前台永远不判定。
        val result = AlertEngine.evaluateExByMarket(state.alerts.toList(), quotes, now.epochMillis, ::alertMarketOf)
        outcome = result
        if (result.judgedQuotes > 0) lastJudgedAt = result.judgedAtMs
        lastFired = state.applyAlertFirings(result.firings)
        // 系统通知栏：这里是**前台**那条通道（随行情轮询走，秒级）；后台另有
        // `AlertCheckWorker`（15 分钟一次，另一个进程），两条通道写回同一份 `alerts.v2`，
        // 所以"一条只响一次"由存储里的 `firedAtMs` 保证，不靠哪条通道先跑。
        // 未授权/未注入（预览、其它宿主）时 AlertNotify 静默返回 false，不发假通知。
        result.firings.forEach { f -> AlertNotify.notifyHit(f.alert, f) }
    }

    // 两个数都显示，因为它们是两件事：
    // 「待触发」= enabled && 未触发（额度闸门 activeAlertCount() 用的就是它）；
    // 「已启用」= enabled 的行数。正常路径下二者相等（触发即 enabled=false），
    // 但存储里若有 enabled=true && firedAtMs!=null 的旧行，只显示一个数就会自相矛盾。
    val active = state.alerts.activeAlertCount()
    val enabledCount = state.alerts.count { it.enabled }
    val firedCount = state.alerts.count { it.fired }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 92.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.stack.size > 1) {
                    IconButton(onClick = { state.back() }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = MaterialTheme.colorScheme.onSurface)
                    }
                    Spacer(Modifier.width(6.dp))
                }
                Text("预警", fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { editor = EditorSeed.blank(editorQuotes) }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp), tint = pal.accent)
                    Spacer(Modifier.width(3.dp))
                    Text("新建", style = MaterialTheme.typography.labelLarge, color = pal.accent)
                }
            }
            Text(
                "到价 / 涨跌幅 / 换手 / 成交量，命中后本页高亮并发系统通知（未授权时只在页内高亮）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
        }

        item {

            //   未接入（预览/其它宿主）· 已授权（并声明后台只有 15 分钟粒度）· 未授权（给授权入口）
            val wired = AlertNotify.wired
            val permitted = remember(permTick, lastJudgedAt) { AlertNotify.permitted }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        !wired -> "系统通知：本机未接入 · 命中只在页内高亮"
                        permitted -> "系统通知已开启 · 前台秒级判定，后台每 15 分钟检查一次"
                        else -> "系统通知未授权 · 命中只在页内高亮"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (wired && !permitted) {
                    TextButton(
                        onClick = { AlertNotify.requestPermission(); permTick++ },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("去授权", style = MaterialTheme.typography.labelMedium, color = pal.accent) }
                }
            }
            // 能力边界：这句必须一直在，哪怕已授权 ——
            // 「已开启」只说明权限给了，不说明系统真的会准时叫醒我们。三件事都是硬限制，

            if (permitted) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "后台检查是系统代理的：15 分钟粒度、需要联网；美股/期货夜盘按各自时段判，" +
                        "港美假期按交易所官方公告的假日表判定（已公告年份内准确；表外年份按周一~周五近似，" +
                        "那几天会多判一次）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        item {
            OsCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(38.dp).clip(OsShapes.control).background(pal.accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Filled.Notifications, contentDescription = null, tint = pal.accent, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (enabledCount == active) "$active 条待触发"
                            else "$active 条待触发（已启用 $enabledCount 条）",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            buildString {
                                append(
                                    when {
                                        lastFired > 0 -> "刚刚命中 $lastFired 条，已停用以防重复提醒"
                                        firedCount > 0 -> "$firedCount 条已触发 · 点行尾「重新启用」可再报一次"
                                        else -> "命中后本页高亮并停用，点「重新启用」可再报"
                                    }
                                )
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        "共 ${state.alerts.size} 条",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 停牌/无法交易：单独一行。塞进上面的副标题会被挤成两行、和右侧「共 N 条」
                // 撞在同一水平线上；这类票永远不可能命中，混进"参与判定"里数就是假数字。
                if (outcome.skippedTradeless > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${outcome.skippedTradeless} 只不可交易或无有效报价，本轮跳过",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f),
                    )
                }
                // 缺判定依据（涨幅预警没昨收 / 换手预警没换手 / 量预警没成交量）：
                // 这类预警一次都不会响，必须说出来，不能让它看起来"在盯着"。
                if (outcome.skippedNoBase > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${outcome.skippedNoBase} 条预警缺少判定依据（无昨收/换手/成交量），本轮跳过",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f),
                    )
                }

                // 只有"刚刚才判过"没法说明问题——真停摆时时间会一直停在 13:40。
                Spacer(Modifier.height(8.dp))
                Text(
                    if (lastJudgedAt > 0) {
                        // 用页面注入的同一个时钟算"距今"：判定本身是 clock() 给的，
                        // 这里若用 System.currentTimeMillis()，定钟样张/探针会算出负数（显示 0 秒）。
                        val age = ((clock().epochMillis - lastJudgedAt) / 1000).coerceAtLeast(0)
                        "上次判定 ${clockOf(lastJudgedAt)} · ${outcome.judgedQuotes} 只参与判定 · 距今 $age 秒" +
                            (outcome.sessionLabel.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "")
                    } else {
                        (if (outcome.skippedTradeless > 0) "尚未判定 · 等待可用报价" else "尚未判定 · 等第一轮行情") +
                            (outcome.sessionLabel.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
            // 集合竞价 / 收盘缓冲：允许判定，但要说明这个价的成色。
            outcome.sessionNote?.let { hint ->
                Text(
                    hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
        }


        // 以为价格没到，其实我们连价格都没拿到新鲜的（判据是数据层的 Quote.stale）。
        val notice = outcome.note
        if (notice != null && state.alerts.isNotEmpty()) {
            item {
                val warnBg = if (LocalOsDarkTheme.current) Color(0xFFF0A03C).copy(alpha = 0.14f) else Color(0xFFFFF4D6)
                val warnInk = if (LocalOsDarkTheme.current) Color(0xFFF0A03C) else Color(0xFF8A5A00)
                Column(
                    Modifier.fillMaxWidth().clip(OsShapes.card).background(warnBg).padding(14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.HourglassEmpty, contentDescription = null, tint = warnInk, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when (outcome.noteKind) {
                                // 休市/时段问题：短标题（完整原因放次行），不能套"数据源降级中"。
                                EvalOutcome.NoteKind.SESSION -> outcome.noteTitle ?: notice
                                else -> if (lastJudgedAt > 0) "数据源降级中，本轮未判定（上次判定 ${clockOf(lastJudgedAt)}）"
                                else "数据源降级中，本轮未判定"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = warnInk,
                            modifier = Modifier.weight(1f),
                        )
                        // 休市/午休不是网络问题，给「重试」只会骗人：它什么都不会改变。
                        if (outcome.noteKind != EvalOutcome.NoteKind.SESSION) {
                            Text(
                                "重试",
                                style = MaterialTheme.typography.labelLarge,
                                color = warnInk,
                                modifier = Modifier.clip(OsShapes.thumb)
                                    .clickable {
                                        retryScope.launch {
                                            runCatching {
                                                state.repo.refreshPage(
                                                    com.ceres.data.PageRequest(
                                                        caller = com.ceres.data.Caller.ALERTS,
                                                        market = com.ceres.data.MarketMode.fromKey(state.market),
                                                        secids = secids,
                                                        urgency = com.ceres.data.Urgency.INTERACTIVE,
                                                        reason = "预警手动重试",
                                                    ),
                                                )
                                                state.repo.manualRefresh(secids)
                                            }
                                            retryTick++
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when (outcome.noteKind) {
                            // 次行给完整原因（含日期/未确认日历等），末句才是"接下来会怎样"。
                            EvalOutcome.NoteKind.SESSION -> notice +
                                (if (lastJudgedAt > 0) " · 上次真正判定 ${clockOf(lastJudgedAt)}" else "")

                            else ->
                                "${outcome.skippedQuotes} 只报价是缓存快照（数据源标为不新鲜）· 陈旧价格不参与判定，避免拿旧价提示「刚触发」。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = warnInk.copy(alpha = 0.85f),
                    )
                }
                Spacer(Modifier.height(18.dp))
            }
        }

        // 行情失败：预警是靠行情判定的，拿不到行情就等于"现在不会响"。
        // 这句话必须说出来，否则页面只会一直显示「等待行情」，看着像还没轮到。
        if (quoteError != null && state.alerts.isNotEmpty()) {
            item {
                OsCard(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.CloudOff, contentDescription = null,
                            tint = if (LocalOsDarkTheme.current) Color(0xFFF0A03C) else Color(0xFF8A5A00),
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("行情取不到，预警暂时无法判定", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "条件都在，只是没有价格可比较。恢复网络后会自动继续检查。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        item { SectionHeader("我的预警") }

        if (state.alerts.isEmpty()) {
            item { EmptyAlerts(onCreate = { editor = EditorSeed.blank(editorQuotes) }) }
        } else {
            items(state.alerts, key = { it.id }) { a ->
                AlertRow(
                    alert = a,
                    quote = byId[a.secid],
                    blockedReason = AlertEngine.blockedReason(byId[a.secid], evidence[a.secid]?.first, statusDay),
                    riskLabel = evidence[a.secid]?.second?.label,
                    onOpen = { state.openSecurity(a.secid, a.name, state.alerts.map { it.secid to it.name }) },
                    onToggle = { on -> state.setAlertEnabled(a.id, on) },
                    onDelete = { state.removeAlert(a.id) },
                    onRearm = { state.rearmAlert(a.id, System.currentTimeMillis()) },
                )
                HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
            }
        }

        item {
            Spacer(Modifier.height(18.dp))
            Text(
                "预警只在本机判定，不上传任何数据。App 前台时随行情刷新秒级判定；" +
                    "退到后台（或关掉 App）后由系统每 15 分钟检查一次并联网取价（系统限制，无法更快），" +

                // 页脚再承诺通知，就是在写一件不会发生的事。
                if (AlertNotify.wired)
                    "命中会发系统通知；每条预警只响一次，要再响得点「重新启用」。"
                else "命中只在页内高亮（本机未接入系统通知）；每条预警只响一次，要再响得点「重新启用」。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            )
        }
    }

    editor?.let { seed ->
        // 换标的（或打开另一只票）时**必须重建编辑器**：`AlertEditor` 内部的
        // `remember{}` 不带 key，只换 `seed` 参数的话界面会停在旧标的、而 `resolved`

        key(seed) {
            AlertEditor(
                state = state,
                seed = seed,
                quotes = quotes,
                day = statusDay,
                watchlist = state.watchlist,
                pendingTarget = pendingEditor,
                onPendingResolved = { switchToPending ->
                    val p = pendingEditor
                    pendingEditor = null
                    // true = 按新标的重建；false = 保留当前编辑（请求作废，什么都不动）
                    if (switchToPending && p != null) editor = p
                },
                onDismiss = {
                    editor = null
                    pendingEditor = null
                },
                onSave = { alert ->

                    if (state.addAlert(alert)) {
                        editor = null
                        pendingEditor = null
                    }
                },
            )
        }
    }
}


@Composable
private fun rememberAlertQuotes(state: AppState, secids: List<String>, tick: Int): Triple<List<Quote>, String?, Int> {
    val key = secids.joinToString(",")
    val period = DisplayPrefs.quoteRefreshSeconds.coerceAtLeast(5)


    // 预警是跨市场的，判定「现在能不能判价」统一用 A 股时钟（同花顺/通达信也是这么做的：
    // 提醒挂在自选上，不跟着列表里哪只票走），所以这里显式传 CN，不是漏参。
    var quotes by remember(key) { mutableStateOf(emptyList<Quote>()) }
    var batch by remember(key) { mutableIntStateOf(0) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, period, state.repo, tick) {
        var first = true
        val checkStatus = secids.any { MarketMode.of(it) == MarketMode.CN }
        var nextCheck = 0L
        while (true) {
            // 1-6：时段闸门按列表里每条 secid 自己的市场算——任一市场可判定就轮询；
            // 旧写法统一按 A 股时钟，美股盘中（北京 21:30–04:00）会直接不轮询。
            val nowMs = System.currentTimeMillis()
            val secidMarkets = secids.map { alertMarketOf(it) }.distinct()
            val liveMarket = secidMarkets.firstOrNull { m ->
                com.ceres.data.clock.MarketClock.canAlert(com.ceres.data.clock.MarketClock.at(nowMs, m), m)
            }
            val gateMarket = liveMarket ?: secidMarkets.firstOrNull() ?: com.ceres.data.clock.MarketClock.ClockMarket.CN
            val st = com.ceres.data.clock.MarketClock.sessionState(
                com.ceres.data.clock.MarketClock.at(nowMs, gateMarket), gateMarket,
            )
            val eff = com.ceres.ui.component.PollPolicy.effectivePeriod(
                period, st, com.ceres.data.perf.DayPolicy.Dataset.QUOTES, gateMarket,
            )
            if (!first && eff <= 0) {
                delay(com.ceres.ui.component.PollPolicy.waitMs(eff, st))
                continue
            }
            first = false
            if (secids.isEmpty()) {
                quotes = emptyList()
                error = null
            } else {
                val now = System.nanoTime()
                if (checkStatus && (nextCheck == 0L || now - nextCheck >= 0L)) {
                    AlertCheck.requestStatusRefresh()
                    nextCheck = now + 30_000_000_000L
                }
                when (val r = withContext(Dispatchers.IO) { state.repo.quotes(secids) }) {
                    is com.ceres.data.Result.Ok -> {
                        quotes = r.value
                        batch++
                        error = null
                    }
                    is com.ceres.data.Result.Err -> error = r.message
                }
            }
            delay(com.ceres.ui.component.PollPolicy.waitMs(eff, st))
        }
    }
    return Triple(quotes, error, batch)
}

// ─────────────────────────────────────────────────────────── 行 / 空态

/** secid → 时钟市场（预警的时段闸门要按每条预警自己的市场算，1-6）。 */
private fun alertMarketOf(secid: String): com.ceres.data.clock.MarketClock.ClockMarket =
    com.ceres.data.MarketMode.of(secid).let { m ->
        when (m) {
            com.ceres.data.MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
            com.ceres.data.MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
            com.ceres.data.MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
            com.ceres.data.MarketMode.CN -> com.ceres.data.clock.MarketClock.ClockMarket.CN
        }
    }

@Composable
private fun AlertRow(
    alert: PriceAlert,
    quote: Quote?,
    blockedReason: String?,
    riskLabel: String?,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onRearm: () -> Unit,
    onOpen: () -> Unit = {},
) {
    val pal = Pal.current
    val tone = if (alert.fired) pal.accent else if (alert.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .clip(OsShapes.control)
            .clickable { onOpen() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(alert.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1)
                Spacer(Modifier.width(6.dp))
                Text(
                    alert.secid.substringAfter('.').padStart(6, '0'),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
                if (alert.fired) {
                    Spacer(Modifier.width(6.dp))
                    Tag("已触发", pal.accent)
                }
                if (!alert.enabled && !alert.fired) {
                    Spacer(Modifier.width(6.dp))
                    Tag("已停用", pal.flat)
                }
            }
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    alert.condition,
                    style = MaterialTheme.typography.labelMedium,
                    color = tone,
                )
                Spacer(Modifier.width(8.dp))
                val status = when {
                    alert.fired -> "触发于 ${clockOf(alert.firedAtMs ?: 0L)}" + (alert.firedPrice?.let { " · ${fmt2(it)}" } ?: "")

                    // 当成现价（Quote.stale 的注释里写死了这条 UI 规矩）。
                    // 只用数据层给的 stale：UI 不再自己判"多旧算旧"（阈值属于数据口径）。
                    blockedReason != null -> "$blockedReason · 不判定"
                    quote != null && quote.stale ->
                        "旧价 ${formatPrice(quote.price)}" + (if (quote.quoteAt > 0) " · ${clockOf(quote.quoteAt)}" else "")
                    // 非价格类预警必须把它正在盯的那个量印出来（2026-12-18 qshot-b）：

                    quote != null -> "现价 ${formatPrice(quote.price)}" + alertWatchText(alert, quote)
                    else -> "等待行情"
                }
                Text(
                    status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                )
            }
            if (riskLabel != null) Text(riskLabel, style = MaterialTheme.typography.labelSmall, color = pal.accent)
        }
        if (alert.fired) {
            TextButton(onClick = onRearm, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("重新启用", style = MaterialTheme.typography.labelSmall, color = pal.accent)
            }
        } else {
            Switch(
                checked = alert.enabled,
                onCheckedChange = onToggle,
                // 无障碍：这一行有四只以上的开关，读屏必须能说出"这是哪只票的预警"，

                modifier = Modifier.semantics {
                    contentDescription = if (alert.enabled) "关闭「${alert.name}」预警" else "开启「${alert.name}」预警"
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = pal.accent,
                ),
            )
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
            Icon(
                Icons.Filled.DeleteOutline,
                contentDescription = "删除预警",
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** 空态：说清"为什么空 + 怎么建第一条"，不留白屏。 */
@Composable
private fun EmptyAlerts(onCreate: () -> Unit) {
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth(), radius = 16.dp) {
        Text("还没有预警", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "预警是「到条件就提醒」的盯盘清单：可以盯价格上下穿、涨跌幅、换手率、成交量。" +
                "在个股详情页点「预警」会自动带上这只票，也可以直接在这里新建任意标的。",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 16.sp,
        )
        Spacer(Modifier.height(10.dp))
        OsButton(
            text = "新建第一条预警",
            onClick = onCreate,
            icon = Icons.Filled.Add,
            style = OsButtonStyle.Filled,
            modifier = Modifier.height(34.dp),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "提示：预警按 secid 存，A 股 1.600519 / 0.300750 这类市场号写错会取不到行情。",
            style = MaterialTheme.typography.labelSmall,
            color = pal.flat,
        )
    }
}

// ─────────────────────────────────────────────────────────── 编辑器

/**
 * 预览开关：`alerts-new` / `alert-new` 样张要停在"新建预警"弹窗上。
 * 只给离屏预览用，真机永不打开（与 `SessionClockOverride` 同类的预览注入手法）。
 */
object AlertEditorPreview {
    var open: Boolean = false
    /** 出图时预填的查询词：留空则用 seed 的 secid（搜索结果列表就不会出现）。 */
    var query: String = ""
}


data class EditorSeed(val secid: String, val name: String, val price: Double) {
    companion object {
        /** 空白新建：默认拿自选第一只 / 或占位。 */
        fun blank(byId: Map<String, Quote>): EditorSeed {
            val first = byId.values.firstOrNull()
            return EditorSeed(first?.secid ?: "", first?.name ?: "", first?.price ?: 0.0)
        }
    }
}

@Composable
internal fun AlertEditor(
    state: AppState,
    seed: EditorSeed,
    quotes: List<Quote>,
    watchlist: List<String>,
    /**
     * 编辑中收到的**新标的**请求（由 [AlertsScreen] 转来；null = 没有）。
     * 处置口径见 [retargetDecision]：同标的不重置、没改过直接切、改过先确认。
     */
    pendingTarget: EditorSeed? = null,
    day: String = MarketClock.now().date,
    /** 处置回调：true = 按新标的重建编辑状态；false = 保留当前编辑（请求作废）。 */
    onPendingResolved: (Boolean) -> Unit = {},
    onDismiss: () -> Unit,
    onSave: (PriceAlert) -> Unit,
) {
    val pal = Pal.current
    val nowMs = remember { System.currentTimeMillis() }
    val byId = remember(quotes) { quotes.associateBy { it.secid } }
    // 标的选择：先用"搜索"（和自选页/搜索页同一套 repo.search + SearchPipeline 排序），

    var code by remember { mutableStateOf(AlertEditorPreview.query.ifBlank { seed.secid }) }
    var picked by remember { mutableStateOf<SearchHit?>(null) }
    var hits by remember { mutableStateOf<List<SearchHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchErr by remember { mutableStateOf<String?>(null) }
    var debounced by remember { mutableStateOf("") }
    var listOpen by remember { mutableStateOf(false) }
    var kind by remember { mutableStateOf(AlertKind.PRICE_ABOVE) }
    var thresholdText by remember {
        mutableStateOf(if (seed.price > 0) fmt2(seed.price * 1.02) else "")
    }
    var todayOnly by remember { mutableStateOf(true) }

    var touched by remember { mutableStateOf(false) }

    // （默认阈值自动回填不算改过）。口径与 [retargetDecision] 一起被探针钉住。
    var edited by remember { mutableStateOf(false) }
    // 改过时进来的新标的先停在确认条上（不叠第二个 Dialog：两层窗口抢焦点/返回键时序都不可靠）。
    var confirmTarget by remember { mutableStateOf<EditorSeed?>(null) }
    val threshold = FastDouble.parse(thresholdText)
    val resolved: Pair<String, String>? =
        picked?.let { it.secid to it.name } ?: resolveSecid(code, byId)
    // 编辑中换标的（通知栏点了另一条预警 / 个股页再点一次「预警」）。


    LaunchedEffect(pendingTarget) {
        val p = pendingTarget ?: return@LaunchedEffect
        when (retargetDecision(resolved?.first, p.secid, edited)) {
            // 同一只标的：不重置、不弹确认条（只把这次请求作废）
            AlertRetarget.SAME_TARGET -> {
                confirmTarget = null
                onPendingResolved(false)
            }
            // 没改过：直接切（父层换 seed，`key(seed)` 会把编辑器按新标的重建）
            AlertRetarget.DIRECT_SWITCH -> {
                confirmTarget = null
                onPendingResolved(true)
            }

            AlertRetarget.CONFIRM -> confirmTarget = p
        }
    }
    // 换标的必须把阈值一起换（Lead m-12）：默认阈值只在「没被碰过且为空」时回填，
    // 而点搜索结果行 / 点自选 chip / 手打另一只代码都只改 code+picked，不重置 thresholdText →
    // 界面写着「价格 ≥ 1515.47」（上一只票现价 ×1.02）、现价却是 41.22，这条预警永远不会响，


    val retarget: (String?) -> Unit = { newId ->
        if (com.ceres.ui.quant.UiKeyRules.retargetChanged(resolved?.first, newId)) {
            thresholdText = ""
            touched = false
        }
    }
    // seed 的价可能是 0（从个股页进来时行情还没到，或预览首帧 quotes 为空）。

    val revision by SecurityStatusStore.revision.collectAsState()
    val seedPrice = remember(resolved, byId, seed, day, revision) {
        val id = resolved?.first ?: return@remember 0.0
        val q = byId[id]
        val status = SecurityStatusStore.lookup(id, day)
        when {
            AlertEngine.blockedReason(q, status, day) != null || q?.stale == true -> 0.0
            q != null -> q.price
            id == seed.secid -> seed.price
            else -> 0.0
        }
    }
    LaunchedEffect(seedPrice, touched) {
        if (!touched && seedPrice <= 0) thresholdText = ""
        else if (!touched && thresholdText.isEmpty()) thresholdText = fmt2(seedPrice * 1.02)
    }
    // 300ms 防抖：拼音连打时中间态不该各发一次请求（SearchPipeline 的同一常量，
    // 搜索页与这里必须一致，否则"搜索页一下就出、预警页还在转"）。
    LaunchedEffect(code) {
        val kw = code.trim()
        if (kw == debounced) return@LaunchedEffect
        if (kw.isEmpty() || kw.contains('.') || kw.filter { it.isDigit() }.length == 6) {
            // secid / 6 位代码不需要搜；直接填完就走 resolveSecid
            debounced = kw
            hits = emptyList()
            searchErr = null
            searching = false
            return@LaunchedEffect
        }
        delay(com.ceres.ui.data.SearchPipeline.DEBOUNCE_MS)
        debounced = kw
    }

    LaunchedEffect(debounced) {
        if (debounced.isEmpty()) return@LaunchedEffect
        if (debounced.contains('.') || debounced.filter { it.isDigit() }.length == 6) return@LaunchedEffect
        searching = true
        searchErr = null
        val mode = when (state.market) {
            Markets.HK -> MarketMode.HK
            Markets.US -> MarketMode.US
            Markets.FUT -> MarketMode.FUT
            else -> MarketMode.CN
        }
        when (val r = state.repo.search(debounced, SearchScope.of(mode))) {
            is com.ceres.data.Result.Ok -> {
                // 排序/去重用搜索页同一份纯函数：同一个关键词在两个页面里的顺序必须一致
                // 只留"能建预警"的标的：板块/概念/地域（`h.market` 是中文类别）没有 secid 行情，

                // 直接把板块摆进预警列表就是挖坑（实测 SearchProbe: mt → 煤炭 BK0437）。
                val ranked = com.ceres.ui.data.SearchPipeline.rank(debounced, r.value)
                    .filter { it.secid.contains('.') }
                    .take(8)
                hits = ranked
                listOpen = true

                // 只认**完全相等**的代码/名称，模糊命中（"茅台"也能搜出"茅台集团"之外一堆）不猜。
                val exact = ranked.firstOrNull { h ->
                    h.code.equals(debounced, ignoreCase = true) || h.name == code.trim()
                }

                // 再点一下的动作，实测出图时就卡在"输入了却还报没认出来"这一格。
                if (picked == null && (exact != null || ranked.size == 1)) picked = exact ?: ranked.first()
            }
            is com.ceres.data.Result.Err -> {
                hits = emptyList()
                searchErr = r.message
                listOpen = true
            }
        }
        searching = false
    }

    // isFinite 与 1e7 上界都是必须的：`"1e999".toDouble()` = Infinity，`> 0` 拦不住，
    // 存进去会渲染成「∞ 元」这条永远不可能触发的预警（上游对应 `Number.isFinite(x) && x > 0`）。
    val valid = resolved != null && threshold != null &&
        threshold.isFinite() && threshold > 0 && threshold < 1e7

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建预警", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth()) {



                confirmTarget?.let { pending ->
                    val incomingName = targetLabel(pending)
                    val currentName = resolved?.let { (id, name) -> name.ifBlank { id.substringAfter('.') } }
                        ?: "当前标的"
                    NoticeBand(Modifier.fillMaxWidth()) {
                        Text(
                            "编辑中收到新标的：$incomingName（${pending.secid.substringAfter('.')}）",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(OsSpacing.xxs))
                        Text(
                            "切换会按新标的重建编辑器，$currentName 这边填的条件不会保存。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(OsSpacing.xxs))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                // 保留 = 这次请求**作废**：除了撤掉确认条，还要告诉父层把
                                // `pendingEditor` 清掉。否则请求一直挂在父层，同一条预警再从通知栏
                                // 点第二次时（EditorSeed 全等 → `LaunchedEffect(pendingTarget)` 不重跑）
                                // 就再也弹不出确认条了 —— 探针 A2 的 `pending == null` 钉住这一条。
                                onClick = {
                                    confirmTarget = null
                                    onPendingResolved(false)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) { Text("保留当前编辑", style = MaterialTheme.typography.labelMedium) }
                            TextButton(
                                onClick = {
                                    confirmTarget = null
                                    onPendingResolved(true)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) { Text("切换到 $incomingName", style = MaterialTheme.typography.labelMedium, color = pal.accent) }
                        }
                    }
                    Spacer(Modifier.height(OsSpacing.s))
                }
                Text("标的", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Field(code, "股票名称 / 代码 / 拼音，如 茅台 / 600519", KeyboardType.Text) {
                    // 手打另一只 6 位代码 / secid 也算换票（resolveSecid 是纯函数，能当场判）
                    edited = true
                    retarget(resolveSecid(it, byId)?.first)
                    code = it
                    picked = null          // 一改输入就作废上一次的选择，否则"选完再改字"会存错标的
                }
                // 认不出就**说出来**：以前输入 43xxxx（北交所）或打错代码时，只有保存按钮变灰，

                val unresolved = resolveSecid(code.trim(), byId) == null && code.trim().isNotEmpty()
                if (unresolved) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "这个代码认不出：支持 6 位 A 股代码（含北交所 43/83/87/88）或带市场的 secid，如 1.600519",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // 搜索结果（边打边出）：点一行就把 secid 与名字填死，后面阈值按它的现价给默认值。
                // 选定之后收起列表："已选：贵州茅台"那一行已经说清了，再摆一排候选会让人
                // 以为还要再点（出图实测就是这样，同一只票出现三遍）。
                if (picked == null && (searching || searchErr != null || (listOpen && hits.isNotEmpty()))) {
                    Spacer(Modifier.height(6.dp))
                    when {
                        searching -> Text("搜索中…", style = MaterialTheme.typography.labelSmall, color = pal.flat)
                        searchErr != null -> Text(
                            "搜索失败：$searchErr（可以直接填 6 位代码）",
                            style = MaterialTheme.typography.labelSmall,
                            color = pal.down,
                        )
                        else -> Column(Modifier.fillMaxWidth()) {
                            hits.forEach { h ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(OsShapes.thumb)
                                        .clickable {
                                            edited = true
                                            retarget(h.secid)   // 换票 → 清掉按上一只票现价算的阈值
                                            picked = h
                                            code = h.secid
                                            listOpen = false
                                        }
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        h.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        h.code,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        h.market,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = pal.accent,
                                    )
                                }
                            }
                        }
                    }
                }


                if (picked != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        // r3m-05：这里原来直接插 `picked.secid`，把数据层的内部键（市场前缀 + 代码，

                        // 又是外部码，会让人以为是两个东西。列表行与搜索页用的都是 `code`，这里对齐。
                        "已选：${picked!!.name}（${picked!!.secid.substringAfter('.') } · ${picked!!.market}）",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                    )
                }

                if (watchlist.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        watchlist.take(8).forEach { id ->
                            val q = byId[id]
                            MiniChip(q?.name ?: id.substringAfter('.'), selected = resolved?.first == id) {
                                edited = true
                                retarget(id)   // 换票 → 清掉按上一只票现价算的阈值（同标的不清）
                                code = id
                                picked = null
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("条件", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                // 六种口径分两行摆（3+3）：用 horizontalScroll 的话「换手率超过/成交量超过」

                AlertKind.entries.chunked(3).forEach { rowKinds ->
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        rowKinds.forEach { k ->
                            MiniChip(k.label, selected = k == kind) {
                                if (k != kind) edited = true   // 换了口径才算改过（重复点同一个 chip 不算）
                                kind = k
                                touched = true

                                thresholdText = when {
                                    k.isPercent -> "5.0"
                                    k == AlertKind.VOLUME -> "10.0"
                                    // 用**当前标的**现价而不是编辑器入口的 seed 价：否则从个股页
                                    // 带着 seed 进来、换成另一只票后再切口径，阈值又变回 seed 那只票的
                                    // 价（同 m-12 的失效路径）。
                                    seedPrice > 0 -> fmt2(if (k == AlertKind.PRICE_BELOW) seedPrice * 0.98 else seedPrice * 1.02)
                                    else -> thresholdText
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Field(thresholdText, "阈值", KeyboardType.Decimal, Modifier.width(96.dp)) {
                        thresholdText = it
                        touched = true
                        edited = true   // 手改了阈值 = 改过（自动回填的默认值不算，见上面 LaunchedEffect）
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(kind.unit, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    MiniChip("仅今日", selected = todayOnly) { if (!todayOnly) { todayOnly = true; edited = true } }
                    Spacer(Modifier.width(6.dp))
                    MiniChip("长期", selected = !todayOnly) { if (todayOnly) { todayOnly = false; edited = true } }
                }
                Spacer(Modifier.height(8.dp))
                // 「长期」不再等于"永不过期"：给 60 天兜底，这一行把两档的到期时间明说出来，

                Text(
                    if (todayOnly) kind.hint else kind.hint + " · 长期预警 $LONG_TERM_DAYS 天后自动失效",
                    style = MaterialTheme.typography.labelSmall,
                    color = pal.flat,
                )
                if (!valid && (touched || resolved == null)) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            resolved == null -> "标的没认出来：从上面的搜索结果里点一行，或直接填 6 位代码 / secid"
                            threshold == null || !threshold.isFinite() || threshold <= 0 -> "阈值要填大于 0 的数字"
                            else -> "阈值太大（上限 1000 万），确认一下小数点"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.down,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    val (secid, name) = resolved ?: return@TextButton
                    val t = threshold ?: return@TextButton
                    onSave(
                        PriceAlert(
                            id = PriceAlert.newId(secid, kind, t, nowMs),
                            secid = secid,
                            name = name,
                            kind = kind,
                            threshold = t,
                            enabled = true,
                            createdAtMs = nowMs,
                            // 「长期」也有兜底：60 天（以前是 null，永不清理，见 Alerts.kt 的
                            // PriceAlert.longTermExpiry 注释）。
                            expiresAtMs = if (todayOnly) PriceAlert.endOfTradingDay(secid, nowMs) else PriceAlert.longTermExpiry(nowMs),
                        ),
                    )
                },
            ) { Text("保存", color = if (valid) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 输入框：BasicTextField 手绘，风格与量化页的 GhostField 一致（不引 TextField 的水波纹）。 */
@Composable
private fun Field(
    value: String,
    placeholder: String,
    keyboard: KeyboardType,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onChange: (String) -> Unit,
) {
    Box(
        modifier
            .clip(OsShapes.thumb)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
            .padding(horizontal = 8.dp, vertical = 7.dp),
    ) {
        if (value.isEmpty()) {
            Text(placeholder, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
        }
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface,
            ),
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(Pal.current.accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun MiniChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val pal = Pal.current
    Box(
        Modifier
            .clip(OsShapes.pill)
            .background(if (selected) pal.accent.copy(alpha = 0.18f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
            .border(
                0.8.dp,
                if (selected) pal.accent.copy(alpha = 0.55f) else androidx.compose.ui.graphics.Color.Transparent,
                OsShapes.pill,
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

// ─────────────────────────────────────────────────────────── 小工具


internal enum class AlertRetarget {
    SAME_TARGET,
    DIRECT_SWITCH,
    CONFIRM,
}

/**
 * 纯函数：当前认出来的标的 [currentSecid]（认不出来时 null）+ 新请求 [incomingSecid] + 是否改过。
 * 探针 `AlertRetargetProbe` 直接断言这三档（含空请求、null 当前标的两个边角）。
 */
internal fun retargetDecision(
    currentSecid: String?,
    incomingSecid: String,
    edited: Boolean,
): AlertRetarget {
    val incoming = incomingSecid.trim()
    // 没带标的的请求（通知 intent 缺 secid 的兜底）不改变编辑状态
    if (incoming.isEmpty()) return AlertRetarget.SAME_TARGET
    if (currentSecid != null && currentSecid.trim() == incoming) return AlertRetarget.SAME_TARGET
    return if (edited) AlertRetarget.CONFIRM else AlertRetarget.DIRECT_SWITCH
}

/** 编辑器里给标的起的称呼：有名字用名字，只有 secid 时退回代码（与列表行同一口径）。 */
private fun targetLabel(seed: EditorSeed): String =
    seed.name.ifBlank { seed.secid.substringAfter('.') }

/** "600519" → "1.600519"（6 开头沪、0/3 开头深）；已经是 secid 就原样返回。 */
internal fun resolveSecid(input: String, byId: Map<String, Quote>): Pair<String, String>? {
    val raw = input.trim()
    if (raw.isEmpty()) return null
    if (raw in byId) return raw to (byId[raw]!!.name)
    if (raw.contains('.')) {
        // 已知 secid 但当前没取到行情：允许建（名字退回代码），只是"现价"要等有行情才显示
        return raw to (byId[raw]?.name ?: raw.substringAfter('.'))
    }
    val digits = raw.filter { it.isDigit() }
    if (digits.length != 6) return null
    val market = when {
        digits.startsWith("6") || digits.startsWith("5") || digits.startsWith("9") -> "1"
        // 北交所（43/83/87/88 开头）在东财腿与深市同用 `0.` 前缀；以前落进 `else -> null`，
        // 于是 43xxxx 的票输入后「保存」永远点不亮、也没有任何提示（r5m-04）。
        digits.startsWith("0") || digits.startsWith("3") || digits.startsWith("1") ||
            digits.startsWith("4") || digits.startsWith("8") -> "0"
        else -> return null
    }
    val secid = "$market.$digits"
    return secid to (byId[secid]?.name ?: digits)
}

/** 展示时间统一用交易所墙上时间（Asia/Shanghai），不看设备时区。 */
private fun clockOf(ms: Long): String {
    if (ms <= 0L) return "—"
    val cal = Calendar.getInstance(MarketClock.ZONE).apply { timeInMillis = ms }
    return String.format(
        Locale.US,
        "%02d-%02d %02d:%02d",
        cal.get(Calendar.MONTH) + 1,
        cal.get(Calendar.DAY_OF_MONTH),
        cal.get(Calendar.HOUR_OF_DAY),
        cal.get(Calendar.MINUTE),
    )
}

/** 行内「正在盯的量」：价格类不追加（现价已经就是它）；其余按 kind 印当前值。 */
private fun alertWatchText(alert: PriceAlert, q: com.ceres.data.Quote): String {
    val pct = com.ceres.data.units.pctChange(
        q.price, q.prevClose, com.ceres.data.units.PctBasis.PREV_CLOSE,
    )
    val u = com.ceres.data.units.Units
    return when (alert.kind) {
        com.ceres.ui.AlertKind.PRICE_ABOVE, com.ceres.ui.AlertKind.PRICE_BELOW -> ""
        com.ceres.ui.AlertKind.PCT_UP, com.ceres.ui.AlertKind.PCT_DOWN ->
            if (pct != null) " · 涨幅 " + u.fmtPct(pct) else ""
        com.ceres.ui.AlertKind.TURNOVER ->
            if (q.turnover > 0) " · 换手 " + u.fmtPct(q.turnover, withSign = false) else ""
        com.ceres.ui.AlertKind.VOLUME ->
            if (q.volume > 0) " · 量 " + com.ceres.data.units.Units.fmtVolume(q.volume) else ""
    }
}
