package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.Edit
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
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.ceres.ui.data.KeyedCheckResult
import com.ceres.ui.data.KeyedField
import com.ceres.ui.data.KeyedSourceHosts
import com.ceres.ui.data.KeyedSourceSpec
import com.ceres.ui.data.maskApiKey
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.launch
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics


@Composable
fun KeyedSourceLoginScreen(
    state: AppState,
    spec: KeyedSourceSpec,
    extra: (@Composable () -> Unit)? = null,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val host = KeyedSourceHosts.current

    val previewFilled = KeyedSourceHosts.isPreview && host?.state(spec.id)?.configured == true
    // 预览定格（已配置样张）时给一份假值：否则"已配置 ****a7f3"挂在空输入框上会自相矛盾
    val previewValues = remember(spec.id, previewFilled) {
        if (!previewFilled) emptyMap()
        else spec.fields.mapIndexed { i, f ->
            f.key to "demo-preview-key-00000000000000" + if (i == 0) "a7f3" else "5c19"
        }.toMap()
    }

    val saved = remember(spec.id, previewFilled) {
        mutableStateOf(spec.fields.associate { it.key to (previewValues[it.key] ?: "") })
    }
    val input = remember(spec.id) {
        mutableStateOf(spec.fields.associate { it.key to (previewValues[it.key] ?: "") })
    }
    var editing by remember(spec.id) { mutableStateOf(!previewFilled) }
    var checking by remember(spec.id) { mutableStateOf(false) }
    var result by remember(spec.id) { mutableStateOf<KeyedCheckResult?>(null) }
    var confirmClear by remember(spec.id) { mutableStateOf<String?>(null) }
    var showWeb by remember(spec.id) { mutableStateOf(false) }
    var webTick by remember(spec.id) { mutableStateOf(0) }

    if (showWeb) {
        KeyedSignupWeb(
            url = spec.signupUrl,
            title = "${spec.name} · 申请 Key",
            reloadToken = webTick,
            onRefresh = { webTick++ },
            onClose = { showWeb = false },
        )
        return
    }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        // ── 顶栏：与设置页、tushare 页、同花顺页同一套尺寸 ──
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = scheme.onSurface)
            }
            Spacer(Modifier.width(2.dp))
            Text(
                spec.name,
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(6.dp))


            Text(
                spec.freeTierNote,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "不会自动联网：只有你点「检查连接」才会发一次请求；不填这个源的 Key，它就不参与调度，也不影响别的源。",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))

            // 「已配置」只看字段有没有值；「上次检查」只读账本（不参与"能不能用"的判断）
            val configured = saved.value.values.any { it.isNotEmpty() }
            val last = host?.lastCheck(spec.id)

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
                                result?.ok == true -> KeyedOk
                                result != null -> KeyedFail
                                else -> scheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            // 三态分开写死（lead 2026-11-24）：
                            //   未配置 / 已保存 · 未检查 / 已保存 · 上次检查成功（2 小时前）
                            // **绝不**把上次的 ok 渲染成"已连接"——换了网络/换了 Key/源挂了，那个绿勾就是假的。
                            // 只有本次会话里刚点出来的结果才允许显示"已连接"。
                            text = when {
                                checking -> "正在检查…"
                                result?.ok == true -> "已连接"
                                result != null -> "连不上"
                                !configured -> "未配置 Key"
                                last == null -> "已保存 · 未检查"
                                last.ok -> "已保存 · 上次检查成功（${agoText(last.atMs)}）"
                                else -> "已保存 · 上次检查失败（${agoText(last.atMs)}）"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        if (checking) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = pal.accent)
                        }
                    }
                    if (!spec.rateLimitNote.isBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "限速 ${spec.rateLimitNote} · 超了会被源侧拒答（不是 App 的问题）",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (host == null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "数据层未接入校验：现在可以填并保存，但点「检查连接」不会真的发请求。",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 字段卡：一个源可能有两个字段（key + secret），全部按表渲染 ──
            OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    spec.fields.forEachIndexed { index, field ->
                        if (index > 0) {
                            Spacer(Modifier.height(12.dp))
                            androidx.compose.material3.HorizontalDivider(
                                Modifier.fillMaxWidth(),
                                thickness = 0.6.dp,
                                color = scheme.outlineVariant.copy(alpha = 0.28f),
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                        KeyedFieldRow(
                            field = field,
                            editing = editing,
                            value = input.value[field.key].orEmpty(),
                            savedValue = saved.value[field.key].orEmpty(),
                            onChange = { input.value = input.value + (field.key to it.trim()) },
                            onPaste = {
                                val text = runCatching { clipboard.getText()?.text?.trim() }.getOrNull().orEmpty()
                                if (text.isNotEmpty()) input.value = input.value + (field.key to text)
                            },
                            onAskClear = { confirmClear = field.key },
                            onEdit = { editing = true },
                        )
                        // 清空二次确认：只对点了「清空」的那个字段展开
                        if (confirmClear == field.key) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(OsShapes.chip)
                                    .background(KeyedFail.copy(alpha = 0.10f))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "清掉就得回申请页重新复制，确认？",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = KeyedFail,
                                    modifier = Modifier.weight(1f),
                                )
                                KeyedSmallAction("取消", null, scheme.onSurfaceVariant) { confirmClear = null }
                                KeyedSmallAction("确认清空", null, KeyedFail) {
                                    input.value = input.value + (field.key to "")
                                    saved.value = saved.value + (field.key to "")
                                    editing = true
                                    result = null
                                    confirmClear = null
                                    host?.clear(spec.id)
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // ── 两个动作：去申请（内嵌 SPA 页）+ 检查连接 ──
                    val canSubmit = !checking && spec.fields.all { f ->
                        !f.secret || input.value[f.key].orEmpty().length >= 8
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KeyedButton(
                            text = "去申请 ${spec.name}",
                            icon = Icons.Filled.OpenInNew,
                            primary = false,
                            enabled = spec.signupUrl.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) { showWeb = true }
                        KeyedButton(
                            text = if (checking) "检查中…" else "检查连接",
                            icon = null,
                            primary = true,
                            enabled = canSubmit,
                            modifier = Modifier.weight(1f),
                        ) {
                            checking = true
                            result = null
                            val values = input.value.filterValues { it.isNotEmpty() }
                            val h = host
                            if (h == null) {
                                // 没接数据层：不假装成功，也不落盘
                                checking = false
                                result = KeyedCheckResult(
                                    ok = false,
                                    message = "数据层未接入校验：值没有保存，也没有发请求。",
                                )
                            } else {
                                scope.launch {
                                    // 不能用 runCatching 包 suspend（block 不是 suspend 上下文）
                                    val res = try {
                                        h.check(spec.id, values)
                                    } catch (e: Throwable) {
                                        KeyedCheckResult(
                                            ok = false,
                                            message = "连不上：检查网络或代理后再试（与 Key 本身无关）。",
                                        )
                                    }
                                    checking = false
                                    result = res
                                    // 只记"什么时候查的、成没成"；回执正文不落盘（可能含服务端英文报错与 request_id）
                                    h.recordCheck(spec.id, System.currentTimeMillis(), res.ok)
                                    if (res.ok) {
                                        h.save(spec.id, values)
                                        saved.value = values.toMutableMap()
                                        editing = false
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            host == null -> "当前构建没有这个源的校验实现，按钮不会发请求。"
                            spec.testEndpoint.isBlank() -> "只有点「检查连接」才会发一次请求（不自动体检）。"
                            else -> "检查会打 ${spec.testEndpoint}，只发一次（不自动体检）。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // ── 结果块：成功/失败都只写一句人话 ──
            result?.let { res ->
                Spacer(Modifier.height(12.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(OsShapes.card)
                        .background(
                            (if (res.ok) KeyedOk else KeyedFail).copy(alpha = 0.10f),
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        if (res.ok) "检查通过" else "检查未通过",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (res.ok) KeyedOk else KeyedFail,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        res.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurface,
                    )
                    if (!res.requestId.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "request_id ${res.requestId}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // ── 源特有扩展（同花顺的三步引导 / 能力矩阵 / 网络诊断走这里）──
            extra?.let {
                Spacer(Modifier.height(14.dp))
                it()
            }

            // ── 能力清单：**静态描述**，不是探测结论（所以没有状态灯、没有「N 项可用」）──
            if (spec.capabilities.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
                        Text(
                            "这个 Key 能换到什么",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(6.dp))
                        spec.capabilities.forEach { line ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                Text(
                                    "·",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    line,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.height(3.dp))
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "以上是申请页写明的能力，不是本机探测结论；真连上了哪些以数据层实际取到的为准。",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 说明型 tint 卡：凭据怎么存（每个源都一样，写一次就够）──
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(OsShapes.card)
                    .background(scheme.surfaceContainerHighest.copy(alpha = 0.45f))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text("凭据怎么存", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "只存在本机，不进备份、不写日志（只留尾 4 位）、不上传任何服务器；换机重填。",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
                if (KeyedSourceHosts.isPreview) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "⚠ 预览构造：本页的额度/端点/结果是离屏样张的定值，真机上一律来自数据层的源表。",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(40.dp))
        }
    }
}

/** 一个字段：查看态显示遮罩串，编辑态是等宽输入框 + 粘贴/清空。 */
@Composable
private fun KeyedFieldRow(
    field: KeyedField,
    editing: Boolean,
    value: String,
    savedValue: String,
    onChange: (String) -> Unit,
    onPaste: () -> Unit,
    onAskClear: () -> Unit,
    onEdit: () -> Unit,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text(field.label, style = MaterialTheme.typography.bodyMedium)
        if (field.hint.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                field.hint,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
                    value = value,
                    onValueChange = onChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(pal.accent),
                    // 输入时也遮罩（有人会在公共场合填），但仍可粘贴/清空
                    visualTransformation = if (field.secret && value.isNotEmpty()) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    decorationBox = { inner ->
                        if (value.isEmpty()) {
                            Text(
                                if (field.secret) "粘贴 ${field.label}" else "填 ${field.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    },
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                KeyedSmallAction("粘贴", Icons.Filled.ContentPaste, pal.accent) { onPaste() }
                KeyedSmallAction("清空", Icons.Filled.Delete, KeyedFail) { onAskClear() }
            }
        } else {

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (field.secret) maskApiKey(savedValue) else savedValue,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                KeyedSmallAction("更换", Icons.Filled.Edit, pal.accent) { onEdit() }
            }
        }
    }
}

/** 44dp 的主/次按钮：与同花顺页那个「检查 Key」同一个高度与圆角。 */
@Composable
private fun KeyedButton(
    text: String,
    icon: ImageVector?,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val bg = when {
        !enabled -> scheme.surfaceContainerHighest.copy(alpha = 0.6f)
        primary -> scheme.primary
        else -> scheme.surfaceContainerHighest.copy(alpha = 0.55f)
    }
    val fg = when {
        !enabled -> scheme.onSurfaceVariant
        primary -> scheme.onPrimary
        else -> scheme.onSurface
    }
    Row(
        modifier
            .height(44.dp)
            .clip(OsShapes.control)
            .background(bg)
            .clickable(enabled = enabled) { onClick() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 行内小动作（粘贴 / 清空 / 取消）：与同花顺页同一个尺寸，不抢主按钮的注意力。 */
@Composable
private fun KeyedSmallAction(
    label: String,
    icon: ImageVector?,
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


@Composable
private fun KeyedSignupWeb(
    url: String,
    title: String,
    reloadToken: Int,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = scheme.onSurface)
            }
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRefresh) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新", tint = scheme.onSurface)
            }
            if (ExternalLinks.available) {
                IconButton(onClick = { ExternalLinks.open(url) }) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = "在浏览器打开", tint = pal.accent)
                }
            }
        }
        androidx.compose.material3.HorizontalDivider(
            thickness = 0.6.dp,
            color = scheme.outlineVariant.copy(alpha = 0.28f),
        )
        WebContent(
            url = url,
            modifier = Modifier.fillMaxWidth().weight(1f),
            readingMode = false,
            reloadToken = reloadToken,
            onClose = onClose,
        )
    }
}


private fun agoText(atMs: Long): String {
    if (atMs <= 0L) return "未知"
    val delta = System.currentTimeMillis() - atMs
    return when {
        delta < 60_000L -> "刚刚"
        delta < 3_600_000L -> "${delta / 60_000L} 分钟前"
        delta < 24 * 3_600_000L -> "${delta / 3_600_000L} 小时前"
        delta < 48 * 3_600_000L -> "昨天"
        // R9-TZ：设备时区 → GMT 真机上"上次登录 03:25"是假的。
        else -> com.ceres.data.clock.MarketClock.clockText(atMs)
    }
}

/** 语义色固定值（不跟涨跌配色翻转）。 */
private val KeyedOk = Color(0xFF22C55E)

/** 同上。 */
private val KeyedFail = Color(0xFFEF4444)
