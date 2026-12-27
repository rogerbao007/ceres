package com.ceres.preview

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import com.ceres.ui.theme.OsFonts
import java.io.File

/**
 * 桌面预览侧装载 MiSans：读 **Android 的同一份** assets 文件，不重复入库。
 *
 * `:preview:render` 是个 JavaExec，工作目录是工程根，所以 `app/src/main/assets/fonts/...`
 * 能直接相对定位；同时兜一下从 `preview/` 或构建目录启动的情况（往上找 `app/src/main/assets`）。
 * 找不到文件就什么都不做——[OsFonts] 回落系统字体，截图仍能出，只是不是 MiSans。
 */
fun installMiSansForPreview() {
    if (OsFonts.isInstalled) return
    val dir = findFontDir() ?: return
    val fonts = OsFonts.weights.mapNotNull { (weight, suffix) ->
        val f = File(dir, "misans_$suffix.ttf")
        if (!f.isFile) null else runCatching { Font(f, weight) }.getOrNull()
    }
    if (fonts.isEmpty()) return
    OsFonts.install(FontFamily(fonts))
}

private fun findFontDir(): File? {
    val candidates = buildList {
        add(File("app/src/main/assets/fonts"))
        add(File("../app/src/main/assets/fonts"))
        var p: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val cur = p ?: return@repeat
            add(File(cur, "app/src/main/assets/fonts"))
            p = cur.parentFile
        }
    }
    return candidates.firstOrNull { File(it, "misans_regular.ttf").isFile }
}
