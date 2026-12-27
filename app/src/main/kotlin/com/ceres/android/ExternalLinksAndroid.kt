package com.ceres.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.ceres.ui.data.ExternalLinks

/**
 * 把「用系统浏览器打开」接到 `ui` 模块的 [ExternalLinks] 挂钩上。
 *
 * `ui` 不依赖 `android.*`（`:preview` 要在桌面上离屏渲染），所以 `Intent.ACTION_VIEW`
 * 只能在这里注入。**不注入的后果**：资讯详情页三处「在浏览器打开」会整块不渲染
 * （这是刻意的——宁可少一个入口，也不给假按钮）。
 */
fun installExternalLinks(context: Context) {
    val app = context.applicationContext
    ExternalLinks.install { url ->
        if (url.isBlank()) return@install
        runCatching {
            app.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
