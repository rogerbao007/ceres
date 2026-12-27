package com.ceres.android

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread


fun installBundledDb(context: Context, root: File) {
    val hasSeed = runCatching { context.assets.open("seeddb/seed.zip").close() }.isSuccess ||
        File(root, "seed-stamp.txt").isFile
    if (!hasSeed) return

    val seedId = runCatching {
        context.assets.open("seeddb/seed-id.txt").bufferedReader().use { it.readText().trim() }
    }.getOrDefault("")
    val want = "vc${BuildConfig.VERSION_CODE}-${seedId.ifBlank { BuildConfig.SEED_DB_ID }}"
    val stamp = File(root, "seed-stamp.txt")
    val libDir = File(root, "localdb")
    if (stamp.isFile && stamp.readText().trim() == want && libDir.isDirectory) return

    thread(isDaemon = true, name = "seed-db-install") {

        // 等开屏撤下再干（无开屏/超时 4s 放行）
        com.ceres.data.perf.StartupSignal.awaitSplashDoneBlocking()
        val t0 = System.nanoTime()
        runCatching {
            root.mkdirs()
            val tmp = File(root, "localdb.tmp")
            tmp.deleteRecursively()
            tmp.mkdirs()


            // 种子一点都没进去，量化那三档照样 0 命中 —— 等于白做。
            // 现在：**种子里的日线数据集与派生矩阵一律覆盖**（它们才是量化依赖的东西），

            // 覆盖是幂等的：下次启动戳相同就整体跳过。
            val existing = libDir.isDirectory
            var entries = 0
            var datasets = 0
            context.assets.open("seeddb/seed.zip").use { raw ->
                ZipInputStream(raw).use { zip ->
                    while (true) {
                        val e = zip.nextEntry ?: break
                        val name = e.name.replace('\\', '/')
                        if (!name.startsWith("localdb/") || e.isDirectory) {
                            zip.closeEntry(); continue
                        }
                        if (".." in name.split('/')) { zip.closeEntry(); continue }
                        val rel = name.removePrefix("localdb/")
                        val wanted = if (!existing) true else when {
                            rel.startsWith("datasets/bars-day-") -> true
                            rel.startsWith("derived/") -> true
                            rel == "meta.json" -> !File(libDir, "meta.json").isFile
                            else -> false
                        }
                        if (!wanted) { zip.closeEntry(); continue }
                        if (rel.startsWith("datasets/")) datasets++
                        val dest = File(if (existing) libDir else tmp, rel)
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out -> zip.copyTo(out, 64 * 1024) }
                        entries++
                        zip.closeEntry()
                    }
                }
            }
            // 全新安装：临时目录原子改名。已有库：上面已经是就地覆盖，不再改名。
            if (!existing) {
                if (!tmp.renameTo(libDir)) {
                    // 极端情况（跨文件系统/权限）退化为逐文件搬
                    tmp.copyRecursively(libDir, overwrite = true)
                    tmp.deleteRecursively()
                }
            } else {
                tmp.deleteRecursively()
            }
            stamp.writeText(want)
            val ms = (System.nanoTime() - t0) / 1_000_000
            com.ceres.data.diag.RuntimeLog.event(
                kind = com.ceres.data.diag.RuntimeLog.Kind.CACHE,
                api = "seed-db",
                detail = "随包基础库已安装（$want，$entries 个文件" +
                    (if (existing) "，已就地覆盖日线/矩阵" else "，全新落盘") + "，${ms}ms）",
                ms = ms,
                ok = true,
            )
        }.onFailure {
            com.ceres.data.diag.RuntimeLog.warn("seed-db", "随包基础库安装失败：${it.message}")
        }
    }
}
