package com.ceres.ui.screen

import com.ceres.ui.data.WatchlistStorage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes

/**
 * 自选二级分类条：`全部 · 分类A · 分类B · ＋`
 *
 * 交互约定（对齐同花顺/雪球的自选分组）：
 *  - 点击页签切换视图；选中的是"某一个分类"时，新加的票就进这个分类；
 *  - 长按页签弹出「重命名 / 删除」，删除只删分类（里面的票跟着分类一起消失，
 *    所以二次确认里写明票数，避免误删一整个组合）；
 *  - 「全部」不可改名、不可删；最后一个分类也不可删（存储层同样拒绝）。
 *
 * 为什么把分类条放在自选页顶部的搜索框下面、过滤档位上面：分类是"看哪一篮子票"，
 * 过滤是"这篮子里只看哪一类"，层级上分类更高，所以放上面。
 */
@Composable
fun WatchlistCategoryBar(state: AppState) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    var dialog by remember { mutableStateOf<CategoryDialog?>(null) }

    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CategoryChip(
            label = "全部",
            count = state.book.total,
            selected = state.category == null,
            onClick = { state.selectCategory(null) },
        )
        state.categories.forEach { name ->
            val list = state.book.of(name)
            CategoryChip(
                label = name,
                count = list.size,
                selected = state.category == name,
                onClick = { state.selectCategory(name) },
                onLongClick = { dialog = CategoryDialog.Menu(name, list.size) },
            )
        }
        // 新建：虚线感的加号胶囊
        Box(
            Modifier
                .height(28.dp)
                .clip(OsShapes.pill)
                .clickable { dialog = CategoryDialog.Edit(null, "") }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Add, null, tint = pal.accent, modifier = Modifier.width(14.dp).height(14.dp))
                Spacer(Modifier.width(3.dp))
                Text("新建", style = MaterialTheme.typography.labelSmall, color = pal.accent)
            }
        }
    }

    when (val d = dialog) {
        null -> Unit
        is CategoryDialog.Edit -> CategoryNameDialog(
            initial = d.initial,
            renaming = d.original != null,
            onDismiss = { dialog = null },
            onConfirm = { name ->
                val ok = if (d.original == null) state.addCategory(name) else state.renameCategory(d.original, name)
                if (ok) dialog = null
            },
            errorHint = { name ->
                when {
                    name.isBlank() -> "分类名不能为空"
                    state.categories.contains(name) && name != d.original -> "已有同名分类"
                    else -> null
                }
            },
        )
        is CategoryDialog.Menu -> AlertDialog(
            onDismissRequest = { dialog = null },
            containerColor = cs.surfaceContainerHigh,
            shape = OsShapes.large,
            title = { Text(d.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "该分类下 ${d.count} 只股票。删除分类会连同其中的自选一起移除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = { dialog = CategoryDialog.Edit(d.name, d.name) }) { Text("重命名", color = pal.accent) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        state.removeCategory(d.name)
                        dialog = null
                    },
                    enabled = state.categories.size > 1,
                ) { Text("删除", color = if (state.categories.size > 1) pal.down else cs.onSurfaceVariant) }
            },
        )
    }
}

private sealed interface CategoryDialog {
    data class Edit(val original: String?, val initial: String) : CategoryDialog
    data class Menu(val name: String, val count: Int) : CategoryDialog
}

@Composable
private fun CategoryChip(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    val bg = if (selected) pal.accent.copy(alpha = 0.22f).compositeOver(cs.surfaceContainerHigh) else cs.surfaceContainerLow
    val fg = if (selected) pal.accent else cs.onSurfaceVariant
    Box(
        Modifier
            .height(28.dp)
            .clip(OsShapes.pill)
            .background(bg)
            .combinedClickableCompat(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 84.dp),
            )
            if (count > 0) {
                Spacer(Modifier.width(4.dp))
                Text(
                    "$count",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = fg.copy(alpha = 0.7f),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * 长按：Compose 的 `clickable` 没有 longClick 重载，用 `combinedClickable` 需要 experimental 标记。
 * 这里用一个两行的薄封装，避免每个调用点都写 `@OptIn`。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit, onLongClick: (() -> Unit)?): Modifier =
    if (onLongClick == null) {
        this.clickable { onClick() }
    } else {
        this.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    }

@Composable
private fun CategoryNameDialog(
    initial: String,
    renaming: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    errorHint: (String) -> String?,
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    var text by remember { mutableStateOf(initial) }
    // 长度上限只认 WatchlistStorage.MAX_NAME_LEN 这一处：以前这里写死 `it.take(12)`、

    // 输入框留 10 个、存进去 8 个，界面与实现两套数字（audit 里叫"界面撒谎"）。

    val trimmed = text.trim()
    val tooLong = trimmed.length > WatchlistStorage.MAX_NAME_LEN
    val hint = if (tooLong) {
        "名称最多 ${WatchlistStorage.MAX_NAME_LEN} 个字（当前 ${trimmed.length} 个）"
    } else {
        errorHint(text)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerHigh,
        shape = OsShapes.large,
        title = { Text(if (renaming) "重命名分类" else "新建分类", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.heightIn(min = 64.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    placeholder = { Text("例如：长线底仓", style = MaterialTheme.typography.bodySmall) },
                    isError = hint != null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (hint == null && text.isNotBlank()) onConfirm(text.trim()) }),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    hint ?: "最多 ${WatchlistStorage.MAX_NAME_LEN} 个字；单市场最多 ${WatchlistStorage.MAX_CATEGORIES} 个分类",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (hint != null) pal.down else cs.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text.trim()) }, enabled = hint == null && text.isNotBlank()) {
                Text(if (renaming) "重命名" else "创建", color = if (hint == null && text.isNotBlank()) pal.accent else cs.onSurfaceVariant)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = cs.onSurfaceVariant) } },
    )
}
