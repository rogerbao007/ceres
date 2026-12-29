package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.OsShapes

/**
 * 语义色提示块（淡色底 + 圆角 + 内边距），用于弹窗/页面里的确认条（如预警编辑器
 * 「编辑中收到新标的」确认条）。
 *
 * 为什么是骨架组件：`tools/background_check.py` 不允许 screen 层自己 `.background(`。
 * 底色与圆角收在这里，页面只给内容；默认 error 10% 底与 `OsShapes.thumb` 沿用迁移前视觉。
 */
@Composable
fun NoticeBand(
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.error,
    shape: Shape = OsShapes.thumb,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .clip(shape)
            .background(tint.copy(alpha = 0.10f))
            .padding(contentPadding),
        content = content,
    )
}
