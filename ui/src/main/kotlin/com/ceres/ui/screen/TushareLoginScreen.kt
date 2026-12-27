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
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.component.OsCard
import com.ceres.ui.data.CapRow
import com.ceres.ui.data.CapState
import com.ceres.ui.data.TushareCaps
import com.ceres.ui.data.TushareCheck
import com.ceres.ui.data.TushareHosts
import com.ceres.ui.data.maskToken
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.launch
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics


@Composable
fun TushareLoginScreen(state: AppState) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val host = TushareHosts.current

    // 预览定格（tushare-ok / tushare-err）里若没有已保存的 token，"有效"那个绿勾就会挂在空输入框上面，
    // 样张自相矛盾；给一份假 token 让遮罩行有东西可露。真机不会走到这里（isPreview = false）。
    val previewToken = if (TushareHosts.isPreview) "demo-preview-0000000000000000000000ab12" else ""
    // 键里带偏好值（B7 同型）：token 只能在本页或设置页改，但"清空 Key"可能来自设置页的
    // 「凭据」组/备份恢复 —— 页停在栈里的时候，无 key 的 remember 会让本页继续显示旧 token。
    var saved by remember(DisplayPrefs.tushareToken) { mutableStateOf(DisplayPrefs.tushareToken.ifEmpty { previewToken }) }
    var editing by remember(DisplayPrefs.tushareToken) {
        mutableStateOf(DisplayPrefs.tushareToken.isEmpty() && previewToken.isEmpty())
    }
    var input by remember(DisplayPrefs.tushareToken) { mutableStateOf(DisplayPrefs.tushareToken.ifEmpty { previewToken }) }
    var checking by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    // 带 key：恢复备份/清空 Key 会同时改 caps，能力矩阵必须跟着变，否则会留着上一次的权限结论。
    val cachedCaps = remember(DisplayPrefs.tushareCaps) { TushareCaps.decode(DisplayPrefs.tushareCaps) }
    // 预览定格会直接给一份能力结果（离屏渲不出"点一下按钮"），此时以它为准
    var caps by remember { mutableStateOf(TushareHosts.previewInitial?.caps ?: cachedCaps) }
    var checkedAt by remember(DisplayPrefs.tushareCheckedAt) { mutableStateOf(DisplayPrefs.tushareCheckedAt) }
    // 初始态：已保存 → 绿「已保存」；预览定格 → 直接摆出 ok/err 两帧
    var result by remember {
        mutableStateOf(
            TushareHosts.previewInitial
                ?: if (saved.isNotEmpty()) {
                    TushareCheck(true, "已保存的 token（未重新校验）", cachedCaps)
                } else {
                    null
                },
        )
    }
    var failure by remember { mutableStateOf<String?>(null) }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        // ── 顶栏：返回箭头 + 标题（与设置页同一套尺寸）──
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = scheme.onSurface)
            }
            Spacer(Modifier.width(2.dp))
            Text(
                "tushare",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                ),
            )
        }

        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(6.dp))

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
                                result?.ok == true -> OkColor
                                result != null -> FailColor
                                else -> scheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                checking -> "正在校验…"
                                result?.ok == true && saved.isNotEmpty() -> "有效 · ${maskToken(saved)}"
                                result?.ok == true -> "有效"
                                result != null -> "无效"
                                saved.isNotEmpty() -> "已保存 · ${maskToken(saved)}"
                                else -> "未配置"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        if (checking) {
                            CircularProgressIndicator(
                                Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = pal.accent,
                            )
                        }
                    }
                    val msg = failure ?: result?.message
                    if (!msg.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(

                            msg,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (result?.ok == true && failure == null) scheme.onSurfaceVariant else FailColor,
                        )
                    }
                    if (result?.ok == true && checkedAt > 0L) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "上次检查：${agoText(checkedAt)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (host == null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "数据层未接入校验：现在可以填并保存 token，但点「校验」不会真的发请求。",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }


            // 只在"有 token 且校验通过"时出现；未校验 / 无 token 时不摆空壳。
            if (result?.ok == true && saved.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "这个 token 能干什么",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            if (caps.isNotEmpty()) {
                                val usable = caps.count { it.state == CapState.USABLE }
                                Text(
                                    "${usable}/${caps.size} 可用",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        if (caps.isEmpty()) {
                            // 数据层还没落能力体检：如实说，不编
                            Text(
                                // 数据层早就接了（`TushareCapabilities.probe` 必返 ≥1 条，见 App.kt:2290）：
                                // 列表为空只可能是这一轮没把明细带回来，原文案说"尚未提供/接入后自动填"
                                // 是过期说明（2026-12-27 文案审计）。
                                "这一轮没有拿到能力清单（检查请求没返回明细，重试一次通常就有）。现在已知的是 token 本身有效。",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                            )
                        } else {
                            caps.forEachIndexed { index, cap ->
                                if (index > 0) Spacer(Modifier.height(7.dp))
                                CapabilityRow(cap)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "灰掉的接口是 tushare 按积分给的权限，攒够积分后点「重新检查能力」即可。",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 输入卡 ──
            OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "访问令牌",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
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
                                onValueChange = { input = it.trim(); failure = null },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                ),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(pal.accent),
                                // 输入时遮罩（有人会在公共场合填），但仍可粘贴/删除
                                visualTransformation = if (input.isNotEmpty()) PasswordVisualTransformation() else VisualTransformation.None,
                                decorationBox = { inner ->
                                    if (input.isEmpty()) {
                                        Text(
                                            "粘贴 tushare token（40 位以上）",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                    inner()
                                },
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            SmallAction("粘贴", Icons.Filled.ContentPaste, pal.accent) {
                                val text = clipboard.getText()?.text?.trim().orEmpty()
                                if (text.isNotEmpty()) {
                                    input = text
                                    failure = null
                                }
                            }
                            SmallAction("清空", Icons.Filled.Delete, FailColor) { confirmClear = true }
                        }
                    } else {
                        Text(
                            maskToken(saved),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant,
                        )
                    }

                    // 清空二次确认：单独一行，不和服务处的按钮抢位置
                    if (confirmClear) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(OsShapes.chip)
                                .background(FailColor.copy(alpha = 0.10f))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "清掉就得去 tushare 后台重新申请，确认？",
                                style = MaterialTheme.typography.labelSmall,
                                color = FailColor,
                                modifier = Modifier.weight(1f),
                            )
                            SmallAction("取消", null, scheme.onSurfaceVariant) { confirmClear = false }
                            SmallAction("确认清空", null, FailColor) {
                                input = ""
                                saved = ""
                                editing = true
                                result = null
                                failure = null
                                confirmClear = false
                                caps = emptyList()
                                checkedAt = 0L
                                if (DisplayPrefs.tushareToken.isNotEmpty()) {
                                    DisplayPrefs.tushareToken = ""
                                    DisplayPrefs.tushareCaps = ""
                                    DisplayPrefs.tushareCheckedAt = 0L
                                    DisplayPrefs.save()
                                    com.ceres.data.tushare.TradeCalCache.clear()
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    // ── 主按钮 ──
                    val canSubmit = !checking && input.length >= 8
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(OsShapes.control)
                            .background(
                                if (canSubmit) scheme.primary else scheme.surfaceContainerHighest.copy(alpha = 0.6f),
                            )
                            .clickable(enabled = canSubmit) {
                                val token = input.trim()
                                checking = true
                                failure = null
                                val h = TushareHosts.current
                                if (h == null) {
                                    // 没接数据层：不假装成功，也不落盘
                                    checking = false
                                    failure = "数据层未接入校验，token 未保存"
                                } else {
                                    scope.launch {
                                        // 不能用 runCatching 包 suspend 调用（它的 block 不是 suspend 上下文）
                                        val res: TushareCheck = try {
                                            h.check(token)
                                        } catch (e: Throwable) {
                                            TushareCheck(false, e.message ?: (e::class.simpleName ?: "校验失败"))
                                        }
                                        checking = false
                                        result = res
                                        failure = if (res.ok) null else res.message
                                        if (res.ok) {
                                            DisplayPrefs.tushareToken = token
                                            saved = token
                                            editing = false
                                            // 能力矩阵也落盘：下次进来先给上次的结论，点「重新检查」才再发请求
                                            caps = res.caps
                                            checkedAt = System.currentTimeMillis()
                                            DisplayPrefs.tushareCaps = TushareCaps.encode(res.caps)
                                            DisplayPrefs.tushareCheckedAt = checkedAt
                                            DisplayPrefs.save()
                                            // token 变了：旧账号拉到的日历/失败冷却要清掉，否则继续用旧数据
                                            com.ceres.data.tushare.TradeCalCache.clear()
                                        }
                                    }
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            when {
                                checking -> "检查能力中…"
                                result?.ok == true && saved.isNotEmpty() && caps.isNotEmpty() -> "重新检查能力"
                                else -> "校验并检查能力"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (canSubmit) scheme.onPrimary else scheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            host == null -> "当前构建没有 tushare 校验实现，按钮不会发请求。"
                            editing && input.isNotEmpty() -> "校验一次约 1 秒，成功才会保存。"
                            saved.isNotEmpty() -> "已保存，换一个再校验会覆盖它。"
                            // 灰按钮要说明"为什么灰"（UI 审计 UI-B-069）：未填 Token 时按钮不可点，

                            input.isEmpty() -> "先在下面粘贴 Token，按钮才会点亮；没有 Key 就去 tushare.pro 注册（个人主页 → 接口 TOKEN）。"
                            else -> "去 tushare.pro 注册后，在「个人主页 → 接口 TOKEN」复制。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 用途说明卡 ──
            OsCard(Modifier.fillMaxWidth(), padding = 0.dp, radius = 20.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
                    Text(
                        "接上之后能补什么",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    UsageLine("A 股估值与换手", "daily_basic 补市盈率、市净率、换手率、流通市值——东财有但会抖。")
                    Spacer(Modifier.height(6.dp))
                    UsageLine("港美日线", "hk_daily / us_daily 补港股美股日 K；东财港美接口经常只给最新一天。")
                    Spacer(Modifier.height(6.dp))
                    UsageLine("交易日历校核", "trade_cal 判断「今天是不是交易日」，免得节假日把分时画成一条直线。")
                }
            }

            Spacer(Modifier.height(14.dp))

            // ── 凭据说明（说明型内容用 tint 底卡，不做成可点按钮）──
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(OsShapes.card)
                    .background(scheme.surfaceContainerHighest.copy(alpha = 0.45f))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text(
                    "凭据怎么存",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "token 只存在本机的 SharedPreferences，不进备份文件、不写进日志（日志只留尾 4 位）、不上传任何服务器。" +
                        "换机请重新填一次。",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
                if (TushareHosts.isPreview) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "⚠ 预览构造：本页的校验结果是离屏样张的定值，不是真实请求。",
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
private fun UsageLine(title: String, body: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
        Text(
            body,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 输入行右侧的小按钮（粘贴/清空）：文字 + 可选图标，不带底色，避免和主按钮抢视觉。 */
@Composable
private fun SmallAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    tint: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(OsShapes.pill)
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(3.dp))
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

/**
 * 能力矩阵的一行：人话名 + 状态标签（可用绿 / 频率受限琥珀 / 无权限灰）。
 *
 * 状态色用固定值而不是涨跌色：A 股配色下 up 是红，拿它标"可用"会让成功的接口看着像故障。
 */
@Composable
private fun CapabilityRow(cap: CapRow) {
    val scheme = MaterialTheme.colorScheme
    val (tint, text) = when (cap.state) {
        CapState.USABLE -> OkColor to "可用"
        CapState.LIMITED -> WarnColor to "频率受限"
        CapState.DENIED -> scheme.onSurfaceVariant.copy(alpha = 0.85f) to "无权限"
        CapState.UNTESTED -> scheme.onSurfaceVariant to "未测"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            cap.label,
            style = MaterialTheme.typography.labelMedium,
            color = if (cap.state == CapState.DENIED || cap.state == CapState.UNTESTED) scheme.onSurfaceVariant else scheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (cap.note.isNotBlank() && cap.state != CapState.USABLE) {
            Text(
                cap.note,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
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


private fun agoText(atMs: Long): String {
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

/** 成功后用固定绿：涨跌配色是红涨绿跌，语义色不能跟着翻转。 */
private val OkColor = Color(0xFF22C55E)

/** 失败用固定红（同上，不跟涨跌色走）。 */
private val FailColor = Color(0xFFEF4444)

/** 限频用固定琥珀（同上）。 */
private val WarnColor = Color(0xFFF59E0B)
