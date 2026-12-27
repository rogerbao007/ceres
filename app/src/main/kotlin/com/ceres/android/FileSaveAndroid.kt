package com.ceres.android

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.ceres.ui.data.FileSaveHost
import com.ceres.ui.data.FileSaveRegistry


@Composable
fun rememberFileSaveHost(context: Context): FileSaveHost {
    // 用 remember 持有暂存文本：Composable 的普通 var 在重组时会丢，

    val pending = remember { arrayOfNulls<String>(1) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        val text = pending[0] ?: return@rememberLauncherForActivityResult
        pending[0] = null
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
    }
    val host = remember(launcher) {
        object : FileSaveHost {
            override fun saveText(suggestedName: String, text: String): Boolean = runCatching {
                pending[0] = text
                launcher.launch(suggestedName)
                true
            }.getOrDefault(false)
        }
    }
    DisposableEffect(host) {
        FileSaveRegistry.install(host)
        onDispose { FileSaveRegistry.install(null) }
    }
    return host
}
