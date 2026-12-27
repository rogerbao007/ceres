package com.ceres.data.screen

import java.io.File

/**
 * 量化成品落盘的**文件读写口**（data 层；arch-check 门禁止 ui 直接碰文件系统）。
 *
 * ui 层的 `QuantSaved` 只负责把一屏成品序列化成文本 / 反序列化；文件的定位、
 * 原子替换与清理都在这里。位置：`<cache>/quant/result.tsv`（`EastmoneyRepository.defaultCacheDir()`）。
 */
object QuantResultFile {
    /** 默认槽（旧调用 / 单槽兼容）。 */
    const val DEFAULT = "result.tsv"


    fun slotName(raw: String): String =
        raw.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.ifEmpty { DEFAULT }

    private fun file(name: String = DEFAULT): File? {
        val base = runCatching { com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir() }.getOrNull() ?: return null
        return runCatching {
            val dir = File(base, "quant")
            if (!dir.exists()) dir.mkdirs()
            File(dir, slotName(name))
        }.getOrNull()
    }

    fun read(name: String = DEFAULT): String? = runCatching {
        val f = file(name) ?: return null
        if (!f.exists()) null else f.readText()
    }.getOrNull()

    fun write(text: String, name: String = DEFAULT): Boolean = runCatching {
        val f = file(name) ?: return false
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (f.exists()) f.delete()
        tmp.renameTo(f)
    }.getOrDefault(false)

    fun clear(name: String = DEFAULT) {
        runCatching { file(name)?.delete() }
    }
}
