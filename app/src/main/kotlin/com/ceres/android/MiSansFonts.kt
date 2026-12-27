package com.ceres.android

import android.content.Context
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import com.ceres.ui.theme.OsFonts

/**
 * 把 MiSans 四个字重从 `assets/fonts/misans_*.ttf` 装进 [OsFonts]。
 *
 * 走 assets 而不是 `res/font`：`res/font` 会把文件名转成资源 ID，桌面预览（`:preview`）
 * 又要读同一份文件，用 assets 两边可以共享同一路径、同一份字节，仓库只存一份 6.5MB。
 *
 * 必须在 `setContent { }` 之前调用一次——`OsTypography` 在首次访问时求值，
 * 晚了第一帧会先用系统字体，随后再整体跳字。
 *
 * ```kotlin
 * // MainActivity.onCreate 内，installWebContentHost() 旁
 * installMiSansFonts(applicationContext)
 * ```
 *
 * 任何一步失败都不抛：缺文件就少装一个字重（Compose 会用相邻字重合成），
 * 全失败则 [OsFonts.isInstalled] 为 false，UI 回落系统字体，App 不会崩。
 */
fun installMiSansFonts(context: Context) {
    if (OsFonts.isInstalled) return
    val assets = context.assets
    val fonts = OsFonts.weights.mapNotNull { (weight, suffix) ->
        val path = "fonts/misans_$suffix.ttf"
        runCatching {
            // 先探测文件存在，避免 Font() 内部在首帧才抛 FileNotFoundException
            assets.open(path).close()
            Font(path, assets, weight)
        }.getOrNull()
    }
    if (fonts.isEmpty()) return
    OsFonts.install(FontFamily(fonts))
}
