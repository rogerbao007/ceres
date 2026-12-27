package com.ceres.preview

import androidx.compose.ui.graphics.toComposeImageBitmap
import com.ceres.ui.theme.CloudAssets
import com.ceres.ui.theme.CloudImageLoader
import java.io.File
import org.jetbrains.skia.Image as SkiaImage

/**
 * 预览侧的云雾位图载入（与 `app/.../CloudAssetsAndroid.kt` 对应）。
 *
 * `render` 这个 JavaExec 的 workingDir 是 preview 子目录（不是工程根，实测
 * `<project>/preview/.`），所以不能写死相对路径 —— 而是从当前目录
 * 逐层往上找 `app/src/main/res/drawable-nodpi`，找到就用。找不到返回 null，
 * `Cloud.kt` 自动退回运行时渲染（保底路径，预览仍能出图，只是慢一档）。
 */
fun installCloudForPreview() {
    val dir = findDrawableNodpi()
    CloudAssets.loader = CloudImageLoader { dark ->
        val f = dir?.resolve("cloud_${if (dark) "dark" else "light"}.png")
        if (f == null || !f.isFile) null else runCatching {
            SkiaImage.makeFromEncoded(f.readBytes()).toComposeImageBitmap()
        }.getOrNull()
    }
}

private fun findDrawableNodpi(): File? {
    var d: File? = File(".").absoluteFile
    repeat(6) {
        val candidate = File(d, "app/src/main/res/drawable-nodpi")
        if (candidate.isDirectory) return candidate
        d = d?.parentFile
    }
    return null
}


/**
 * 预览侧的 dock 底版安装：从 `app/src/main/res/drawable-nodpi/dock_plate_{dark,light}_{level}.png` 读。
 * 找不到目录时静默跳过（`dockPlate` 会退回实时 `glassSurface`，出图不会失败）。
 */
fun installDockPlatesForPreview() {
    val dir = findDrawableNodpi() ?: return
    com.ceres.ui.component.DockPlateAssets.loader =
        com.ceres.ui.component.DockPlateLoader { dark, level ->
            val t = if (dark) "dark" else "light"
            val l = level.name.lowercase().let { if (it == "off") "strong" else it }
            val f = java.io.File(dir, "dock_plate_${t}_$l.png")
            if (!f.exists()) null
            else org.jetbrains.skia.Image.makeFromEncoded(f.readBytes()).toComposeImageBitmap()
        }
}
