package com.ceres.data.global


object NameFallback {


    val RULES: List<String> = listOf(
        "1 源给的名字（非空白、非 secid、非裸代码）",
        "2 本地缓存快照名",
        "3 裸代码（去掉市场前缀）",
        "4 「—」",
    )

    fun resolve(secid: String, quoteName: String?, snapshotName: String? = null): String {
        val bare = secid.substringAfter('.', secid).trim()
        val src = quoteName?.trim().orEmpty()
        if (src.isNotEmpty() && !src.equals(secid, true) && !src.equals(bare, true)) return src
        val snap = snapshotName?.trim().orEmpty()
        if (snap.isNotEmpty() && !snap.equals(secid, true) && !snap.equals(bare, true)) return snap
        if (bare.isNotEmpty()) return bare
        return "—"
    }
}
