package com.ceres.ui.data


interface FileSaveHost {

    fun saveText(suggestedName: String, text: String): Boolean
}

/** 宿主注入点。未注入时 [save] 返回 false（调用方走剪贴板兜底）。 */
object FileSaveRegistry {
    @Volatile
    var host: FileSaveHost? = null

    fun install(h: FileSaveHost?) { host = h }

    fun save(suggestedName: String, text: String): Boolean =
        runCatching { host?.saveText(suggestedName, text) ?: false }.getOrDefault(false)
}
