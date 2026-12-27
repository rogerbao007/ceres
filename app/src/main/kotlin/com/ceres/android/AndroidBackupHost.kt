package com.ceres.android

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.ceres.ui.data.BackupHost
import com.ceres.ui.data.BackupOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext


class AndroidBackupHost(private val activity: ComponentActivity) : BackupHost {

    /**
     * 一次只有一次选择在飞：`suspend` 的 export/import 各占一个待决对象。
     * 用 `CompletableDeferred<Uri?>` 而不是回调 + 状态机，是因为调用方是协程（Backup.kt 那边 suspend）。
     */
    private var pending: CompletableDeferred<Uri?>? = null

    private val createDocument: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.CreateDocument(JSON_MIME)) { uri ->
            pending?.complete(uri)
        }

    private val openDocument: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            pending?.complete(uri)
        }

    override suspend fun exportLocal(fileName: String, json: String): BackupOutcome {
        val uri = awaitPick { createDocument.launch(fileName) }
            ?: return BackupOutcome(false, CANCELLED)
        return withContext(Dispatchers.IO) {
            runCatching {
                val resolver = activity.contentResolver
                resolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                } ?: error("无法打开写入流")
                BackupOutcome(true, "已保存到 ${describe(uri)}（${json.toByteArray(Charsets.UTF_8).size} 字节）", uri.toString())
            }.getOrElse { e ->
                BackupOutcome(false, "写入失败：${e.message ?: e::class.simpleName}")
            }
        }
    }

    override suspend fun importLocal(): BackupOutcome {
        // 有些文件管理器把 .json 报成 octet-stream / text/plain，所以三种 MIME 都收。
        val uri = awaitPick { openDocument.launch(IMPORT_MIMES) }
            ?: return BackupOutcome(false, CANCELLED)
        return withContext(Dispatchers.IO) {
            runCatching {
                val text = activity.contentResolver.openInputStream(uri)?.use { input ->
                    input.readBytes().toString(Charsets.UTF_8)
                } ?: error("无法打开读取流")
                if (text.isBlank()) error("文件是空的")
                BackupOutcome(true, "已读取 ${describe(uri)}", text)
            }.getOrElse { e ->
                BackupOutcome(false, "读取失败：${e.message ?: e::class.simpleName}")
            }
        }
    }


    private suspend fun awaitPick(launch: () -> Unit): Uri? {
        pending?.complete(null)
        val deferred = CompletableDeferred<Uri?>()
        pending = deferred
        launch()
        return try {
            deferred.await()
        } finally {
            if (pending === deferred) pending = null
        }
    }


    private fun describe(uri: Uri): String = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull() ?: uri.toString()

    private companion object {
        const val JSON_MIME = "application/json"
        val IMPORT_MIMES = arrayOf(JSON_MIME, "text/plain", "application/octet-stream")
        const val CANCELLED = "已取消"
    }
}

/** 便于宿主一行注入；保持和 `InstallMiSansFonts` 一样的幂等风格。 */
fun installBackupHost(activity: ComponentActivity) {
    com.ceres.ui.data.BackupHostRegistry.host = AndroidBackupHost(activity)
}

@Suppress("unused")
private fun Context.noop() = Unit
