package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.data.BackupCodec
import com.ceres.ui.data.BackupCollector
import com.ceres.ui.data.BackupHostRegistry
import com.ceres.ui.data.BackupOutcome
import com.ceres.ui.data.RemoteBackup
import com.ceres.ui.data.WebDavClient
import com.ceres.ui.data.backupFileName
import com.ceres.ui.component.MonoBlock
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.launch
import androidx.compose.material3.HorizontalDivider

// 由 SettingsScreen.kt 拆出（同 package internal 可见，行为不变）。

/** WebDAV 结果的颜色：成功绿、失败红 —— 和延迟面板一样用语义色，不借用涨跌色。 */
internal val BackupOkColor = Color(0xFF22C55E)


@Composable
internal fun BackupSection(expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<BackupOutcome?>(null) }
    var formatPreview by remember { mutableStateOf<String?>(null) }
    var remote by remember { mutableStateOf<List<RemoteBackup>>(emptyList()) }
    val host = remember { BackupHostRegistry.effective() }

    // 预览环境没有人手点「查看备份格式」，先摊开前几行，截图里能看出等宽块的质感
    // pref-sync-ok: 预览引导的一次性 bootstrap（读 store 句柄与"首次是否已填"，不是会变的可视偏好，也没有要同步的单例）
    LaunchedEffect(Unit) {
        if (DisplayPrefs.store == null && formatPreview == null) {
            formatPreview = BackupCodec.encode(BackupCollector.collect(APP_VERSION))
                .lineSequence().take(6).joinToString("\n")
        }
    }

    fun run(label: String, block: suspend () -> BackupOutcome) {
        if (busy.isNotEmpty()) return
        busy = label
        scope.launch {
            val out = runCatching { block() }.getOrElse { e ->
                BackupOutcome(false, "${label}失败：${e.message ?: e::class.simpleName}")
            }
            status = out
            busy = ""
        }
    }

    CollapsibleSection(
        title = "备份",
        expanded = expanded,
        onToggle = onToggle,
        summary = status?.message?.take(24) ?: "本地文件 / WebDAV · 设置 + 四市场自选 + 预警",
    ) {
        // 文案按**实际装进去的东西**写：`BACKUP_KV_KEYS` 自 2026-11-25 起是空的，

        SectionCaption(
            "本地文件",
            "一份 JSON 装下设置、四市场自选、价格预警，换机直接导入；量化池与分析简报是派生数据不进去，" +
                "API Key / WebDAV 密码也不进去（连密文都不进：换机解不开，写了反而让人以为恢复了）",
        )
        GroupCard {
            ActionRow(
                icon = Icons.Filled.Save,
                title = "导出到文件",
                subtitle = "文件名 ceres-backup-yyyyMMdd-HHmm.json",
                tint = pal.accent,
            ) {
                run("导出") {
                    val json = BackupCodec.encode(BackupCollector.collect(APP_VERSION))
                    formatPreview = json.lineSequence().take(6).joinToString("\n")
                    host.exportLocal(backupFileName(), json)
                }
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.Restore,
                title = "从文件恢复",
                subtitle = "先校验格式与版本，失败自动回滚",
                tint = Color(0xFF7C6BF0),
            ) {
                run("导入") {
                    val read = host.importLocal()
                    if (!read.ok || read.data == null) return@run read
                    val (payload, error) = BackupCodec.decodeOrError(read.data)
                    if (payload == null) BackupOutcome(false, "解析失败：$error")
                    else BackupCollector.apply(payload).let { out ->
                        BackupOutcome(out.ok, "${read.message} → ${out.message}")
                    }
                }
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.Description,
                title = "查看备份格式",
                subtitle = if (formatPreview == null) "展开 JSON 前几行，确认带了哪些键" else "再点一次收起",
                tint = MaterialTheme.colorScheme.onSurface,
            ) {
                formatPreview = if (formatPreview == null) {
                    BackupCodec.encode(BackupCollector.collect(APP_VERSION)).lineSequence().take(6).joinToString("\n")
                } else {
                    null
                }
            }
            formatPreview?.let { preview ->
                // 等宽预览块的样式（字体/底/圆角/内边距）收在 `component/MonoBlock.kt`，
                // 页面不再自己写 `.background(`（arch-check 的"裸 background"门）。
                MonoBlock(
                    preview + "\n…",
                    modifier = Modifier
                        .padding(horizontal = 14.dp)
                        .padding(bottom = 12.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionCaption("WebDAV 云端", "兼容坚果云 / Nextcloud / 群晖；只上传 JSON，不传密码")
        GroupCard {
            EditRow(Icons.Filled.Link, "服务器地址", DisplayPrefs.webdavUrl, "https://dav.jianguoyun.com/dav/") {
                DisplayPrefs.webdavUrl = it
                DisplayPrefs.save()
            }
            Hairline()
            EditRow(Icons.Filled.AlternateEmail, "用户名 / 邮箱", DisplayPrefs.webdavUser, "you@example.com") {
                DisplayPrefs.webdavUser = it
                DisplayPrefs.save()
            }
            Hairline()
            EditRow(Icons.Filled.Lock, "密码 / 应用密码", DisplayPrefs.webdavPassword, "在网盘后台生成的应用密码", password = true) {
                DisplayPrefs.webdavPassword = it
                DisplayPrefs.save()
            }
            Hairline()
            EditRow(Icons.Filled.Folder, "远端目录", DisplayPrefs.webdavPath, "ceres/") {
                DisplayPrefs.webdavPath = it
                DisplayPrefs.save()
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.CloudUpload,
                title = "立即备份",
                subtitle = "上传到远端目录，目录不存在会自动创建",
                tint = pal.accent,
            ) {
                run("上传") {
                    val creds = webdavProblem()
                    if (creds != null) return@run BackupOutcome(false, creds)
                    val json = BackupCodec.encode(BackupCollector.collect(APP_VERSION))
                    client().put(backupFileName(), json)
                }
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.CloudDownload,
                title = "从云端恢复",
                subtitle = "取远端最新一份（按修改时间），同样先校验再覆盖",
                tint = Color(0xFF3B82F6),
            ) {
                run("云端恢复") {
                    val problem = webdavProblem()
                    if (problem != null) return@run BackupOutcome(false, problem)
                    val c = client()
                    val listing = c.list(5)
                    if (!listing.ok) return@run listing
                    val names = (listing.data ?: "").lineSequence()
                        .map { it.substringBefore('\t') }
                        .filter { it.isNotBlank() }
                        .toList()
                    if (names.isEmpty()) return@run BackupOutcome(false, "云端还没有备份文件，先点「立即备份」")
                    val latest = names.first()
                    // r3d-07：把"我到底用了哪一份、它什么时候改的"一起写进回执 —— 云端恢复会覆盖

                    val latestWhen = (listing.data ?: "").lineSequence()
                        .firstOrNull { it.startsWith("$latest\t") }
                        ?.split('\t')?.getOrNull(2).orEmpty()
                    val got = c.get(latest)
                    if (!got.ok || got.data == null) return@run got
                    val (payload, error) = BackupCodec.decodeOrError(got.data)
                    if (payload == null) BackupOutcome(false, "云端文件解析失败：$error")
                    else BackupCollector.apply(payload).let { out ->
                        BackupOutcome(out.ok, "已下载 $latest" + (if (latestWhen.isBlank()) "" else "（修改时间 $latestWhen）") + " → ${out.message}")
                    }
                }
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.List,
                title = "查看云端备份",
                subtitle = "最近 5 份，点条目直接恢复那一份",
                tint = MaterialTheme.colorScheme.onSurface,
            ) {
                run("列目录") {
                    val problem = webdavProblem()
                    if (problem != null) return@run BackupOutcome(false, problem)
                    val out = client().list(5)
                    if (out.ok && out.data != null) {
                        remote = out.data!!.lineSequence()
                            .mapNotNull { line ->
                                val parts = line.split('\t')
                                if (parts.isEmpty()) null else RemoteBackup(
                                    name = parts[0],
                                    sizeBytes = parts.getOrNull(1)?.toLongOrNull() ?: 0L,
                                    lastModified = parts.getOrNull(2).orEmpty(),
                                )
                            }
                            .take(5)
                            .toList()
                    }
                    out
                }
            }
            remote.forEach { file ->
                Hairline()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            run("恢复 $file.name") {
                                val c = client()
                                val got = c.get(file.name)
                                if (!got.ok || got.data == null) return@run got
                                val (payload, error) = BackupCodec.decodeOrError(got.data)
                                if (payload == null) BackupOutcome(false, "解析失败：$error")
                                else BackupCollector.apply(payload)
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(file.name, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (file.sizeBytes > 0) formatBytes(file.sizeBytes) else "—",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        file.lastModified.substringAfter(" ").take(18).ifBlank { "—" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.Wifi,
                title = "测试连接",
                subtitle = "只发 PROPFIND，不上传任何数据",
                tint = Color(0xFF3FB6C8),
            ) {
                run("测试连接") {
                    val problem = webdavProblem()
                    if (problem != null) return@run BackupOutcome(false, problem)
                    client().test()
                }
            }
            Hairline()
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("状态", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.weight(1f))
                    Text(
                        when {
                            busy.isNotEmpty() -> "$busy…"
                            status == null -> "尚未操作"
                            status!!.ok -> "成功"
                            else -> "失败"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = when {
                            busy.isNotEmpty() -> MaterialTheme.colorScheme.onSurfaceVariant
                            status == null -> MaterialTheme.colorScheme.onSurfaceVariant
                            status!!.ok -> BackupOkColor
                            else -> BackupFailColor
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                status?.let { s ->
                    Spacer(Modifier.height(3.dp))
                    Text(
                        s.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (s.ok) MaterialTheme.colorScheme.onSurfaceVariant else BackupFailColor,
                        lineHeight = 15.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "密码只留在本机的 SharedPreferences 里，不写进备份 JSON；换机后需要重新填一次。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(8.dp))
    }
}


internal fun webdavProblem(): String? = when {
    DisplayPrefs.webdavUrl.isBlank() -> "先填服务器地址（例如 https://dav.jianguoyun.com/dav/）"
    !DisplayPrefs.webdavUrl.startsWith("http") -> "服务器地址要以 http:// 或 https:// 开头"
    DisplayPrefs.webdavUser.isBlank() -> "先填用户名"
    DisplayPrefs.webdavPassword.isBlank() -> "先填密码/应用密码"
    else -> null
}


internal const val WEBDAV_TIMEOUT_MS = 20_000

internal fun client(): WebDavClient = WebDavClient(
    baseUrl = DisplayPrefs.webdavUrl,
    username = DisplayPrefs.webdavUser,
    password = DisplayPrefs.webdavPassword,
    remoteDir = DisplayPrefs.webdavPath,
    timeoutMs = WEBDAV_TIMEOUT_MS,
)

/** 输入行：图标 + 小标题 + 一行文本框（密码走 PasswordVisualTransformation）。 */
@Composable
internal fun EditRow(
    icon: ImageVector,
    label: String,
    value: String,
    placeholder: String,
    password: Boolean = false,
    onChange: (String) -> Unit,
) {
    val pal = Pal.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconWell(icon, pal.accent)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(pal.accent),
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                decorationBox = { inner ->
                    Box {
                        if (value.isEmpty()) {
                            Text(
                                placeholder,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
        }
    }
}

/** 0.6dp 分隔线。同 package 内 KeyedSourcesScreen 也有同名 private，
 *  写成 internal 会与其冲突（Conflicting overloads），所以各文件各留一份 private。 */
@Composable
private fun Hairline() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}
