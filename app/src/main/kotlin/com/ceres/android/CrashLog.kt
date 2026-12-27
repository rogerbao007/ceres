
package com.ceres.android

import android.content.Context
import android.util.Log
import com.ceres.data.diag.RuntimeLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashLog {

    private const val TAG = "ceres-crash"

    /** 保留多少个崩溃文件（每个几 KB，留 10 个够看出"是不是同一个位置反复崩"）。 */
    private const val KEEP = 10

    private const val DIR = "crashes"

    /**
     * 装钩子。**幂等**：重复调用只会更新 context，不会套娃（否则一次崩溃会写 N 份文件）。
     */
    fun install(context: Context) {
        val app = context.applicationContext
        appContext = app
        val dir = File(app.filesDir, DIR)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev is Hooking) {
            prev.context = app
            return
        }
        Thread.setDefaultUncaughtExceptionHandler(Hooking(app, prev))
    }

    /** 最近一次崩溃的可读摘要（诊断页直接展示用）；没有就是 null。 */
    fun lastCrash(): String? = runCatching {
        val dir = crashesDir() ?: return null
        dir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
            ?.let { lastCrashFromFile(it) }
    }.getOrNull()

    @Volatile
    private var appContext: Context? = null


    private fun crashesDir(): File? = appContext?.let { File(it.filesDir, DIR) }

    private fun lastCrashFromFile(f: File): String? = runCatching {
        val text = f.readText()
        val head = text.lineSequence().take(14).joinToString("\n")
        "（${f.name}）\n$head"
    }.getOrNull()

    private class Hooking(var context: Context?, private val prev: Thread.UncaughtExceptionHandler?) :
        Thread.UncaughtExceptionHandler {

        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching { write(t, e) }
            // 一定交回上一个 handler：系统那边的"应用已停止"与日志上报照常发生。
            prev?.uncaughtException(t, e)
        }

        private fun write(thread: Thread, e: Throwable) {
            val dir = File(context?.filesDir ?: return, DIR).apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val body = buildString {
                append("time=").append(Date().toString()).append('\n')
                append("thread=").append(thread.name).append('\n')
                append("type=").append(e.javaClass.name).append('\n')
                append("message=").append(e.message ?: "").append('\n')
                append("--- stack ---\n")
                append(e.stackTraceToString())
            }
            runCatching { File(dir, "crash-$stamp.txt").writeText(body) }
            Log.e(TAG, "崩溃已落盘：crash-$stamp.txt\n${e.javaClass.simpleName}: ${e.message}")

            runCatching { RuntimeLog.warn("crash", "${e.javaClass.simpleName}: ${e.message ?: ""}") }
            prune(dir)
        }

        private fun prune(dir: File) {
            runCatching {
                val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
                    ?: return
                files.drop(KEEP).forEach { it.delete() }
            }
        }
    }
}
