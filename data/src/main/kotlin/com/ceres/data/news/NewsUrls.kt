package com.ceres.data.news


object NewsUrls {

    /** 已知支持 https 的财经站点（可注册域名后缀）。 */
    private val HTTPS_SUFFIXES = listOf(
        "eastmoney.com",
        "sina.com.cn",
        "sina.cn",
        "10jqka.com.cn",
        "cls.cn",
        "stcn.com",
        "cs.com.cn",
        "cnstock.com",
        "yicai.com",
        "jiemian.com",
        "21jingji.com",
        "nbd.com.cn",
        "hexun.com",
        "jrj.com.cn",
        "cnfol.com",
        "wallstreetcn.com",
        "gelonghui.com",
        "xueqiu.com",
        "thepaper.cn",
        "caixin.com",
    )

    /** 协议相对地址（`//host/path`）补全成 https。 */
    fun preferHttps(url: String): String {
        val u = url.trim()
        if (u.isEmpty()) return u
        if (u.startsWith("//")) return "https:$u"
        val scheme = u.substringBefore("://", "").lowercase()
        if (scheme != "http") return u
        val host = hostOf(u).lowercase()
        if (host.isEmpty()) return u
        return if (supportsHttps(host)) "https://" + u.substringAfter("://") else u
    }

    /** 是否值得尝试 https（抓取器用来决定"先 https 再回退 http"）。 */
    fun supportsHttps(host: String): Boolean = HTTPS_SUFFIXES.any { s ->
        host == s || host.endsWith(".$s")
    }

    /** 取主机名（小写、去掉端口与 userinfo）；解析不出来返回空串。 */
    fun hostOf(url: String): String {
        val u = url.trim()
        val afterScheme = when {
            u.startsWith("//") -> u.substring(2)
            u.contains("://") -> u.substringAfter("://")
            else -> u
        }
        return afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .substringBefore(':')
            .lowercase()
    }


    fun displayHost(url: String): String = hostOf(url).removePrefix("www.")
}
