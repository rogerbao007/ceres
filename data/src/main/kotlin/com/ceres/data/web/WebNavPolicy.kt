package com.ceres.data.web


object WebNavPolicy {

    /** 交给 WebView 自己加载的重点：[decide] 的返回值为它时，宿主返回 false。 */
    const val IN_APP = "in-app"

    /** 拦下来不动（页面停在原地）。宿主返回 true。 */
    const val BLOCK = "block"


    private val SYSTEM_SCHEMES = setOf("tel", "mailto", "sms")


    fun decide(url: String?, isMainFrame: Boolean): String {
        if (!isMainFrame) return IN_APP
        val scheme = schemeOf(url) ?: return BLOCK
        return when (scheme) {
            "https" -> IN_APP
            "http" -> BLOCK
            in SYSTEM_SCHEMES -> "system"
            else -> BLOCK
        }
    }

    /** 取小写 scheme；没有 `:` 或 `:` 前为空 → null。 */
    fun schemeOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val i = url.indexOf(':')
        if (i <= 0) return null
        val s = url.substring(0, i).lowercase()
        // scheme 只允许字母开头 + 字母数字/+-.
        if (s.isEmpty() || !s[0].isLetter()) return null
        if (!s.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
        return s
    }
}
