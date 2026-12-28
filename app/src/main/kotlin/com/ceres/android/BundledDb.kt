package com.ceres.android

import android.content.Context
import com.ceres.data.diag.RuntimeLog
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

private const val SEED = "seeddb/seed.zip"
private val daily = Regex("localdb/datasets/bars-day-[012]-raw/(index\\.bin|[0-9]{4}\\.pack)")

/** 只清理本安装器的同级暂存目录，绝不沿符号链接递归。 */
private fun discardStage(path: Path) {
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        Files.newDirectoryStream(path).use { children -> children.forEach { discardStage(it) } }
    }
    Files.deleteIfExists(path)
}

/**
 * 调用方持有数据层共享写锁。已有目录（包括清空后保留的 meta、旧版本、部分库）一律不碰。
 * APK 资产只读：先验完整 ZIP（包括中央目录），再流式解压到同文件系统，最后一次性发布。
 * 没有随包资产的开发构建仍能在线建库；校验或 I/O 失败不发布半库，也不退化为逐文件覆盖。
 */
internal fun installBundledDb(context: Context, root: File, checkActive: () -> Unit) {
    checkActive()
    val parent = root.toPath()
    val library = parent.resolve("localdb")
    val stage = parent.resolve(".seed-stage")
    discardStage(stage)
    if (Files.exists(library, LinkOption.NOFOLLOW_LINKS)) return
    val assets = context.assets
    if ("seed.zip" !in assets.list("seeddb").orEmpty()) return
    val expected = assets.open("seeddb/seed.sha256").bufferedReader().use { it.readText().trim() }
    require(expected.matches(Regex("[0-9a-f]{64}"))) { "种子摘要格式错误" }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    assets.open(SEED).use { input ->
        while (true) {
            checkActive()
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    val actual = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    check(actual == expected) { "基础库 SHA-256 校验失败" }

    Files.createDirectories(parent)
    Files.createDirectory(stage)
    try {
        val seen = mutableSetOf<String>()
        var total = 0L
        ZipInputStream(assets.open(SEED).buffered()).use { zip ->
            while (true) {
                checkActive()
                val entry = zip.nextEntry ?: break
                val name = entry.name
                require(daily.matches(name) && seen.add(name) && seen.size <= 256) { "基础库条目不合法" }
                val dest = stage.resolve(name.removePrefix("localdb/"))
                Files.createDirectories(dest.parent)
                Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW).use { out ->
                    var size = 0
                    while (true) {
                        checkActive()
                        val n = zip.read(buffer)
                        if (n < 0) break // 读至 EOF，ZipInputStream 同时校验 CRC
                        size += n
                        total += n
                        require(size <= 16 * 1024 * 1024 && total <= 128L * 1024 * 1024) { "种子解压超限" }
                        out.write(buffer, 0, n)
                    }
                    require(size > 0) { "基础库存在空文件" }
                }
                zip.closeEntry()
            }
        }
        for (market in 0..2) {
            val prefix = "localdb/datasets/bars-day-$market-raw/"
            if (market == 2 && seen.none { it.startsWith(prefix) }) continue
            require("${prefix}index.bin" in seen && "${prefix}0000.pack" in seen) { "基础库缺少市场索引或数据包" }
        }
        checkActive()
        check(Files.notExists(library, LinkOption.NOFOLLOW_LINKS)) { "安装期间库目录已创建" }
        Files.move(stage, library, StandardCopyOption.ATOMIC_MOVE)
        RuntimeLog.event(
            kind = RuntimeLog.Kind.CACHE, api = "seed-db", ms = 0, ok = true,
            detail = "已安装基础库 ${BuildConfig.SEED_DB_ID}，${seen.size} 个文件，$total 字节",
        )
    } finally {
        discardStage(stage)
    }
}
