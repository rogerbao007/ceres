package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.WebContent
import com.ceres.ui.data.ExternalLinks
import com.ceres.ui.data.CapRow
import com.ceres.ui.data.CapState
import com.ceres.ui.data.HithinkCaps
import com.ceres.ui.data.HithinkCheck
import com.ceres.ui.data.HithinkError
import com.ceres.ui.data.HithinkErrors
import com.ceres.ui.data.HithinkHosts
import com.ceres.ui.data.maskApiKey
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.launch
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics



private const val KEY_ADMIN_URL = "https://fuyao.aicubes.cn/admin/"

/** tushare/hithink 这类 Key 的形状：字母数字与 `_-`，16~128 位。只用来判断"像不像 Key"。 */
private val KEY_SHAPE = Regex("^[A-Za-z0-9_-]{16,128}$")

@Composable
fun HithinkLoginScreen(state: AppState) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val host = HithinkHosts.current

    // 预览定格（已填 Key 的样张）时给一份假 Key，否则"已授权"挂在空输入框上会自相矛盾。
    val previewKey = if (HithinkHosts.isPreview && HithinkHosts.previewHasKey) {
        "demo-preview-key-0000000000a7f3"
    } else {
        ""
    }
    // 键里带偏好值（B7 同型）：Key 也可能在设置页「数据源」组里被清空/由备份恢复写入，
    // 本页停在栈里时无 key 的 remember 会继续显示旧的"已保存"状态。
    var saved by remember(DisplayPrefs.hithinkApiKey) { mutableStateOf(DisplayPrefs.hithinkApiKey.ifEmpty { previewKey }) }
    var editing by remember(DisplayPrefs.hithinkApiKey) {
        mutableStateOf(DisplayPrefs.hithinkApiKey.isEmpty() && previewKey.isEmpty())
    }
    var input by remember(DisplayPrefs.hithinkApiKey) { mutableStateOf(DisplayPrefs.hithinkApiKey.ifEmpty { previewKey }) }
    var checking by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    // 带 key：能力结论来自偏好，恢复备份/清 Key 后必须重解，不能留着上一次的矩阵。
    val cachedCaps = remember(DisplayPrefs.hithinkCaps) { HithinkCaps.decode(DisplayPrefs.hithinkCaps) }
    var caps by remember { mutableStateOf(HithinkHosts.previewInitial?.caps ?: cachedCaps) }
    // 已体检过（含上次结果）才算"测过"；否则矩阵四行写「未测」
    var tested by remember {
        mutableStateOf(HithinkHosts.previewInitial?.ok == true || cachedCaps.isNotEmpty())
    }
    var checkedAt by remember(DisplayPrefs.hithinkCheckedAt) { mutableStateOf(DisplayPrefs.hithinkCheckedAt) }

    var diagnosing by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf<String?>(null) }
    var result by remember {
        mutableStateOf(
            HithinkHosts.previewInitial ?: if (saved.isNotEmpty() && cachedCaps.isNotEmpty()) {
                HithinkCheck(true, "上次检查的能力（未重新校验）", cachedCaps)
            } else {
                null
            },
        )
    }
    // ── 内嵌「API Key 管理」页 ──
    var showWeb by remember { mutableStateOf(false) }
    var webTick by remember { mutableStateOf(0) }

    var clipboardKey by remember { mutableStateOf<String?>(null) }

    if (showWeb) {
        KeyAdminWeb(
            url = KEY_ADMIN_URL,
            reloadToken = webTick,
            onRefresh = { webTick++ },
            onClose = {
                showWeb = false
                // 回来先看一眼剪贴板：是 Key 的形状就给一条"填入"提示，**不自动校验**
                clipboardKey = runCatching { clipboard.getText()?.text?.trim() }.getOrNull()
                    ?.takeIf { KEY_SHAPE.matches(it) }
            },
        )
        return
    }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        // ── 顶栏：与设置页、tushare 页同一套尺寸 ──
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = scheme.onSurface)
            }
            Spacer(Modifier.width(2.dp))
            Text(
                "同花顺官方 API",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                ),
            )
        }

        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(6.dp))

            // ── 说明：这是什么、要不要填 ──
            Text(
                "官方 A 股数据（fuyao.aicubes.cn），用 X-api-key 认证。Key 在自己的账号页自取；" +
                    "不填则本源完全不参与调度，不会影响其它数据源。",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))

            // ── 状态卡 ──
            OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = when {
                                checking -> Icons.Filled.Schedule
                                result?.ok == true -> Icons.Filled.CheckCircle
                                result != null -> Icons.Filled.ErrorOutline
                                else -> Icons.Filled.Key
                            },
                            contentDescription = null,
                            tint = when {
                                checking -> pal.accent
                                result?.ok == true -> HithinkOk
                                // error == null 且 ok == false = "还没配"，不是"配错了"：画中性灰
                                result != null && result?.error == null -> scheme.onSurfaceVariant
                                result != null -> HithinkFail
                                else -> scheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                checking -> "正在检查…"
                                result?.ok == true && saved.isNotEmpty() -> "已授权 · ${maskApiKey(saved)}"
                                result?.ok == true -> "已授权"
                                result?.ok == false && result?.error == null -> "未配置"
                                // 按真实错误分类给标题：「网络不通」显示成「未授权」会把人引到 fuyao 后台
                                // 反复复制 Key（真机反馈），标题必须自己会说话。
                                result?.error == HithinkError.NETWORK -> "连不上"
                                result?.error == HithinkError.NO_PERMISSION -> "没权限"
                                result?.error == HithinkError.NOT_READY -> "数据未就绪"
                                result?.error == HithinkError.RATE_LIMITED -> "被限流"
                                result?.error == HithinkError.UNAUTH -> "Key 无效"
                                result != null -> "未授权"
                                saved.isNotEmpty() -> "已保存 · ${maskApiKey(saved)}"
                                else -> "未配置"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        if (checking) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = pal.accent)
                        }
                    }

                    val msg = result?.message
                    if (!msg.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            // 失败时是 [HithinkErrors.actionable] 的可操作中文，不是错误码
                            msg,
                            style = MaterialTheme.typography.labelSmall,
                            color = when {
                                result?.ok == true -> scheme.onSurfaceVariant
                                result?.error == null -> scheme.onSurfaceVariant
                                else -> HithinkFail
                            },
                        )
                    }
                    if (!result?.requestId.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "request_id ${result?.requestId}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (result?.ok == true && checkedAt > 0L) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "上次检查：${hithinkAgo(checkedAt)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (host == null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "数据层未接入校验：现在可以填并保存 Key，但点「检查 Key」不会真的发请求。",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))


            KeyGuideCard(
                onOpen = { showWeb = true },
                onExternal = if (ExternalLinks.available) {
                    { ExternalLinks.open(KEY_ADMIN_URL) }
                } else {
                    null
                },
            )

            Spacer(Modifier.height(14.dp))

            // ── Key 输入卡 ──
            OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("X-api-key", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        if (!editing && saved.isNotEmpty()) {
                            Text(
                                "修改",
                                style = MaterialTheme.typography.labelMedium,
                                color = pal.accent,
                                modifier = Modifier
                                    .clip(OsShapes.pill)
                                    .clickable { editing = true; input = saved; confirmClear = false }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    // 从网页回来检出的 Key：只给一条"填入"，点完才进输入框；仍然要点「检查 Key」才发请求
                    clipboardKey?.takeIf { it != saved }?.let { found ->
                        Spacer(Modifier.height(6.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(OsShapes.chip)
                                .background(pal.accent.copy(alpha = 0.12f))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Filled.ContentPaste,
                                contentDescription = null,
                                tint = pal.accent,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "检测到剪贴板里的 Key（尾 4 位 ${found.takeLast(4)}）",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "填入",
                                style = MaterialTheme.typography.labelMedium,
                                color = pal.accent,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(OsShapes.pill)
                                    .clickable {
                                        input = found
                                        editing = true
                                        confirmClear = false
                                        clipboardKey = null
                                    }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (editing) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(OsShapes.chip)
                                .background(scheme.surfaceContainerHighest.copy(alpha = 0.55f))
                                .border(0.8.dp, scheme.outlineVariant.copy(alpha = 0.5f), OsShapes.chip)
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicTextField(
                                value = input,
                                onValueChange = { input = it.trim() },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                ),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(pal.accent),
                                // 输入时也遮罩（有人会在公共场合填），但仍可粘贴/清空
                                visualTransformation = if (input.isNotEmpty()) {
                                    PasswordVisualTransformation()
                                } else {
                                    VisualTransformation.None
                                },
                                decorationBox = { inner ->
                                    if (input.isEmpty()) {
                                        Text(
                                            "粘贴 X-api-key",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                    inner()
                                },
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            HithinkSmallAction("粘贴", Icons.Filled.ContentPaste, pal.accent) {
                                val text = clipboard.getText()?.text?.trim().orEmpty()
                                if (text.isNotEmpty()) input = text
                            }
                            HithinkSmallAction("清空", Icons.Filled.Delete, HithinkFail) { confirmClear = true }
                        }
                    } else {
                        Text(
                            maskApiKey(saved),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant,
                        )
                    }

                    if (confirmClear) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(OsShapes.chip)
                                .background(HithinkFail.copy(alpha = 0.10f))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "清掉就得回 fuyao 后台重新复制，确认？",
                                style = MaterialTheme.typography.labelSmall,
                                color = HithinkFail,
                                modifier = Modifier.weight(1f),
                            )
                            HithinkSmallAction("取消", null, scheme.onSurfaceVariant) { confirmClear = false }
                            HithinkSmallAction("确认清空", null, HithinkFail) {
                                input = ""
                                saved = ""
                                editing = true
                                result = null
                                caps = emptyList()
                                tested = false
                                checkedAt = 0L
                                confirmClear = false
                                DisplayPrefs.hithinkApiKey = ""
                                DisplayPrefs.hithinkCaps = ""
                                DisplayPrefs.hithinkCheckedAt = 0L
                                DisplayPrefs.save()
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    val canSubmit = !checking && input.length >= 8
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(OsShapes.control)
                            .background(if (canSubmit) scheme.primary else scheme.surfaceContainerHighest.copy(alpha = 0.6f))
                            .clickable(enabled = canSubmit) {
                                val key = input.trim()
                                checking = true
                                val h = HithinkHosts.current
                                if (h == null) {
                                    // 没接数据层：不假装成功，也不落盘
                                    checking = false
                                    result = HithinkCheck(
                                        ok = false,
                                        message = "数据层未接入校验，Key 未保存",
                                        error = null,
                                    )
                                } else {
                                    scope.launch {
                                        // 不能用 runCatching 包 suspend（block 不是 suspend 上下文）
                                        val res: HithinkCheck = try {
                                            h.check(key)
                                        } catch (e: Throwable) {
                                            HithinkCheck(
                                                ok = false,
                                                message = HithinkErrors.actionable(
                                                    com.ceres.ui.data.HithinkError.NETWORK,
                                                ),
                                                error = com.ceres.ui.data.HithinkError.NETWORK,
                                            )
                                        }
                                        checking = false
                                        result = res
                                        tested = res.ok
                                        if (res.ok) {
                                            DisplayPrefs.hithinkApiKey = key
                                            saved = key
                                            editing = false
                                            caps = res.caps
                                            checkedAt = System.currentTimeMillis()
                                            DisplayPrefs.hithinkCaps = HithinkCaps.encode(res.caps)
                                            DisplayPrefs.hithinkCheckedAt = checkedAt
                                            DisplayPrefs.save()
                                        }
                                    }
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            when {
                                checking -> "检查中…"
                                tested -> "重新检查"
                                else -> "检查 Key"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (canSubmit) scheme.onPrimary else scheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            host == null -> "当前构建没有同花顺校验实现，按钮不会发请求。"
                            saved.isNotEmpty() -> "已保存；换一个再检查会覆盖它。"
                            else -> "只有点这个按钮才会发一次请求（不自动体检）。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 网络诊断：只在"连不上"时才需要，所以做成一行文字入口，不占版面 ──
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (diagnosing) "网络诊断（体检中…）" else "网络诊断",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                    modifier = Modifier.clickable(enabled = !diagnosing) {
                        diagnosing = true
                        scope.launch {
                            diag = host?.diagnose()?.ifBlank { "当前构建没有诊断实现。" } ?: "当前构建没有诊断实现。"
                            diagnosing = false
                        }
                    },
                )
                Spacer(Modifier.weight(1f))
                Text(
                    // 这行是"点一下会检查什么"，不是"已经检查出什么"（UI 审计 UI-B-068：
                    // 审计把它读成了结果清单，因为没写"会"字）。加上动词，语义就只剩一种读法。
                    "点一下会检查：DNS / 代理 / 证书 / 实际响应",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
            }

            diag?.let { text ->
                Spacer(Modifier.height(6.dp))
                OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 16.dp) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            text,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                            color = scheme.onSurface,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "复制",
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.primary,
                            modifier = Modifier.clickable {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(text))
                            },
                        )
                    }
                }
            }

            // ── 能力矩阵（未测就是未测）──
            OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "这个 Key 能干什么",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            when {
                                !tested -> "未测"
                                else -> "${caps.count { it.state == CapState.USABLE }}/${caps.size} 可用"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (tested) scheme.onSurfaceVariant else HithinkWarn,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    HithinkCaps.IDS.forEachIndexed { index, id ->
                        if (index > 0) Spacer(Modifier.height(7.dp))
                        val row = caps.firstOrNull { it.id == id }
                        HithinkCapabilityRow(
                            label = HithinkCaps.labelOf(id),
                            // row == null 就是没测过：写「未测」，不写「可用」
                            state = row?.state,
                            note = row?.note.orEmpty(),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "「未授权 / 无权限」是账号侧的数据集权限，不是 App 配置错误；" +
                            "本页只在点按钮时发一次请求，平时不打扰官方接口。",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 说明型 tint 卡：这源补什么 + 凭据怎么存 ──
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(OsShapes.card)
                    .background(scheme.surfaceContainerHighest.copy(alpha = 0.45f))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text("接上之后能补什么", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "官方行情快照与历史 K 线可做交叉校验（东财/腾讯抖动时比对）；交易日历校核避免节假日画出直线；" +
                        "估值快照补市盈率/市净率。不填 Key 时这些能力全部不启用。",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Text("凭据怎么存", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Key 只存在本机 SharedPreferences，不进备份、不写日志（只留尾 4 位）、不上传任何服务器；换机重填。",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
                if (HithinkHosts.isPreview) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "⚠ 预览构造：本页结果是离屏样张的定值，不是真实请求。",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(40.dp))
        }
    }
}


@Composable
private fun HithinkCapabilityRow(label: String, state: CapState?, note: String) {
    val scheme = MaterialTheme.colorScheme
    val (tint, text) = when (state) {
        CapState.USABLE -> HithinkOk to "可用"
        CapState.LIMITED -> HithinkWarn to "频率受限"
        CapState.DENIED -> scheme.onSurfaceVariant.copy(alpha = 0.85f) to "未授权"
        CapState.UNTESTED -> scheme.onSurfaceVariant to "未测"
        null -> HithinkWarn to "未测"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (state == CapState.DENIED || state == CapState.UNTESTED) scheme.onSurfaceVariant else scheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (note.isNotBlank()) {
            Text(
                note,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = tint,
            modifier = Modifier
                .clip(OsShapes.pill)
                .background(tint.copy(alpha = 0.14f))
                .padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun HithinkSmallAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    tint: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier.clip(OsShapes.pill).clickable { onClick() }.padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(3.dp))
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}


private fun hithinkAgo(atMs: Long): String {
    val diff = System.currentTimeMillis() - atMs
    if (diff < 0) return "刚刚"
    val minutes = diff / 60_000L
    return when {
        minutes < 1 -> "刚刚"
        minutes < 60 -> "${minutes} 分钟前"
        minutes < 60 * 24 -> "${minutes / 60} 小时前"
        else -> "${minutes / (60 * 24)} 天前"
    }
}

/** 语义色固定值（不跟涨跌配色翻转）。 */
private val HithinkOk = Color(0xFF22C55E)

/** 同上。 */
private val HithinkFail = Color(0xFFEF4444)

/** 限频 / 未测用琥珀：不静音也不警报。 */
private val HithinkWarn = Color(0xFFF59E0B)


@Composable
private fun KeyGuideCard(onOpen: () -> Unit, onExternal: (() -> Unit)?) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val steps = listOf(
        "用同花顺账号登录（页面会跳转一次，登录态留在 App 内）",
        "进「API Key 管理」→ 点「创建 API Key」，别名填 ceres",
        "Key 只显示一次，复制后回到这里粘贴",
    )
    OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Key, contentDescription = null, tint = pal.accent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    "获取 API Key",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "三步",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            steps.forEachIndexed { index, text ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Box(
                        Modifier
                            .size(16.dp)
                            .clip(OsShapes.pill)
                            .background(pal.accent.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${index + 1}",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = pal.accent,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        lineHeight = 16.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            // 主按钮：整块可点，44dp 高（与 tushare 页的「校验并保存」同一尺寸）
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(OsShapes.control)
                    .background(scheme.primary)
                    .clickable(onClick = onOpen),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "打开同花顺 API Key 管理",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (onExternal != null) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "页面在 App 内打开，与系统浏览器不共享登录态",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                        modifier = Modifier.weight(1f),
                    )
                    Row(
                        Modifier
                            .clip(OsShapes.pill)
                            .clickable { onExternal() }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.OpenInNew,
                            contentDescription = null,
                            tint = pal.accent,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "在浏览器打开",
                            style = MaterialTheme.typography.labelSmall,
                            color = pal.accent,
                        )
                    }
                }
            }
        }
    }
}


@Composable
private fun KeyAdminWeb(
    url: String,
    reloadToken: Int,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = scheme.onSurface)
            }
            Spacer(Modifier.width(2.dp))
            Text(
                "API Key 管理",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "刷新",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                modifier = Modifier
                    .clip(OsShapes.pill)
                    .clickable { onRefresh() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            if (ExternalLinks.available) {
                Text(
                    "浏览器",
                    style = MaterialTheme.typography.labelMedium,
                    color = pal.accent,
                    modifier = Modifier
                        .clip(OsShapes.pill)
                        .clickable { ExternalLinks.open(url) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(scheme.outlineVariant.copy(alpha = 0.3f)))
        Box(Modifier.fillMaxSize()) {
            WebContent(
                url = url,
                modifier = Modifier.fillMaxSize(),
                readingMode = false,
                reloadToken = reloadToken,
                onClose = onClose,
            )
        }
    }
}
