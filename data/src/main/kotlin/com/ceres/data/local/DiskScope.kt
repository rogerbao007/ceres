package com.ceres.data.local

import java.io.File


object DiskScope {

    @Volatile
    var versionTag: String = ""
        private set

    /** 上一次 [apply] 清掉的旧版本目录数（诊断/探针可读）。 */
    @Volatile
    var prunedDirs: Int = 0
        private set

    /** 注入版本号，并清掉其它版本的派生缓存。必须在建仓库（建缓存）之前调用。 */
    fun apply(tag: String) {
        versionTag = tag.trim()
    }

    /** 给一个基准目录，返回"这一版该用哪些目录"的判定（测试与多目录共用）。 */
    fun scoped(base: File): File = if (versionTag.isEmpty()) base else File(base, "v$versionTag")

    /**
     * 清掉 `<base>/global/<tag>/v*` 里除当前版本以外的目录（港美的版本分层）。
     *
     * 为什么单独一支：[prune] 只扫 `<base>/v*`，而港美目录是 `<base>/global/<tag>/v<code>/`
     * —— 多下沉了两层，`prune(base)` 永远清不到。2026-12-03 之前港美**根本没过版本作用域**
     * （所以这个问题不显现）；一旦给它加了 scoped（`GlobalRepository.defaultCacheDir`），
     * 就必须同时给出配套的清理入口，否则"旧版目录永远留着"这个毛病只是换了个位置。
     */
    fun pruneGlobal(base: File): Int {
        if (versionTag.isEmpty()) return 0
        val global = File(base, "global")
        val tags = global.listFiles()?.filter { it.isDirectory } ?: return 0
        var n = 0
        for (tag in tags) n += prune(tag)
        return n
    }

    /** 清掉 `<base>/v*` 里除当前版本以外的目录。返回清掉的目录数。 */
    fun prune(base: File): Int {
        if (versionTag.isEmpty()) return 0
        val keep = "v$versionTag"
        var n = 0
        base.listFiles()?.forEach { f ->
            val name = f.name
            if (f.isDirectory && name.startsWith("v") && name != keep && name.drop(1).all { it.isDigit() }) {
                if (runCatching { f.deleteRecursively() }.getOrDefault(false)) n++
            }
        }
        prunedDirs = n
        return n
    }

    /**
     * 清掉**未分版本时代**留在根上的 `RepoCache` 条目（`k<hex>.oc`）。
     *
     * 1.9.32 及以前 `RepoCache` 直接写在 `ceres-cache/` 根上，分版本后这些文件再也不会被读到，
     * 也永远不会被 `prune` 清（`prune` 只看 `v*` 兄弟目录）——不处理就是白占磁盘。
     * **只删根上 `*.oc`**：`skel/`、`tdx-codes/` 等目录一律不动（它们仍在使用同一份根目录）。
     */
    fun pruneLegacyCacheFiles(base: File): Int {
        if (versionTag.isEmpty()) return 0
        var n = 0
        base.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".oc")) {
                if (runCatching { f.delete() }.getOrDefault(false)) n++
            }
        }
        return n
    }


    fun currentDir(base: File): File = scoped(base)
}
