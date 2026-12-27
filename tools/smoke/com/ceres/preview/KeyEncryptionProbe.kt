// gate: full
package com.ceres.preview

import com.ceres.ui.data.KeyCipher
import com.ceres.ui.data.KeyCipherRegistry
import com.ceres.ui.data.KeyCrypto
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.PrefSpecs
import java.io.File


fun main() {
    val report = StringBuilder()
    var pass = 0
    var fail = 0
    fun check(name: String, ok: Boolean, detail: String = "") {
        if (ok) pass++ else fail++
        report.appendLine("${if (ok) "PASS" else "FAIL"}  $name${if (detail.isEmpty()) "" else " —— $detail"}")
    }

    // ── 0. 环境 ────────────────────────────────────────────────────────────────
    //
    // 探针跑在纯 JVM：没有 Android Keystore，`KeyCipherRegistry.host == null`，
    // 生效的是内存态兜底（明文只在进程内存里，落盘是 `mem:<id>`）。这正是"无 Keystore 环境"的

    check("无宿主时生效的是内存态兜底", KeyCipherRegistry.host == null && !KeyCipherRegistry.isHardwareBacked)

    // 一个假宿主：既验证"宿主存在时走宿主"，也用来模拟"宿主全挂"（两个方法都返回 null）。
    class FakeCipher(private val broken: Boolean = false) : KeyCipher {
        override fun encrypt(plain: String): String? = if (broken) null else "fake:" + plain.reversed()
        override fun decrypt(body: String): String? =
            if (broken || !body.startsWith("fake:")) null else body.removePrefix("fake:").reversed()
        override val label: String get() = if (broken) "假·坏掉的" else "假·可用"
    }

    // ── 1. 落盘形态 ────────────────────────────────────────────────────────────
    val secret = "TEST_ONLY_9f8e7d_fixture"
    val sealed = KeyCrypto.seal(secret)
    check("seal 带版本前缀", sealed.startsWith(KeyCrypto.PREFIX), sealed.take(16))
    check("密文里不含明文", !sealed.contains(secret) && !sealed.contains("9f8e7d"))
    check("空串不产生密文", KeyCrypto.seal("") == "")
    check("isSealed 只认本前缀", KeyCrypto.isSealed(sealed) && !KeyCrypto.isSealed(secret))

    // ── 2. 往返 ────────────────────────────────────────────────────────────────
    check("内存态往返一致", KeyCrypto.open(sealed) == secret)
    val cn = "中文密钥·带空格 and 符号/+=="
    check("中文往返一致", KeyCrypto.open(KeyCrypto.seal(cn)) == cn)
    check("空串解出空串", KeyCrypto.open("") == "")

    // ── 3. 坏数据：返回空串、不抛 ───────────────────────────────────────────────
    fun noThrow(name: String, fn: () -> String) {
        val got = runCatching { fn() }
        check("$name 不抛异常", got.isSuccess, got.exceptionOrNull()?.toString().orEmpty())
        check("$name 返回空串", got.getOrNull() == "", "得到「${got.getOrNull().orEmpty()}」")
    }
    // 错误版本前缀：按"不是密文"处理，原样返回（老明文同理），绝不抛
    val wrongPrefix = "enc:v9:whatever"
    check("错误前缀原样当明文返回", KeyCrypto.open(wrongPrefix) == wrongPrefix)
    noThrow("坏 base64（aes 段是垃圾）", { KeyCrypto.open("${KeyCrypto.PREFIX}aes:!!!!") })
    noThrow("被截断的密文", { KeyCrypto.open("${KeyCrypto.PREFIX}aes:AAAAAAAAAAAAAAAA") })
    noThrow("内存态 id 不存在", { KeyCrypto.open("${KeyCrypto.PREFIX}mem:deadbeef") })

    // 宿主全挂：Keystore 产物（`aes:` body）解不出来 → 空串；内存态产物不受影响（预览仍可读）
    KeyCipherRegistry.install(FakeCipher(broken = true))
    noThrow("宿主解不开 Keystore 产物", { KeyCrypto.open(KeyCrypto.PREFIX + "aes:AAAA") })
    check("宿主挂了不影响内存态产物", KeyCrypto.open(sealed) == secret)
    val sealedWhileBroken = KeyCrypto.seal("another-secret")
    check("宿主加密失败时退回内存态（不落明文）",
        sealedWhileBroken.startsWith(KeyCrypto.PREFIX) && !sealedWhileBroken.contains("another-secret"),
        sealedWhileBroken.take(20))
    // 宿主可用时走宿主
    KeyCipherRegistry.install(FakeCipher(broken = false))
    val viaFake = KeyCrypto.seal("host-secret")
    check("宿主可用时走宿主", viaFake.startsWith(KeyCrypto.PREFIX) && KeyCrypto.isSealed(viaFake) &&
        KeyCrypto.open(viaFake) == "host-secret")
    KeyCipherRegistry.install(null)
    check("卸载宿主后回到内存态", !KeyCipherRegistry.isHardwareBacked)

    // ── 4~6. DisplayPrefs 落盘 / 迁移 / 保留密文 / 清空 ─────────────────────────
    //
    // 顺序有讲究：这些断言必须在 `DisplayPrefs.load()` **之前**播种，因为 load() 是一次性的，
    // 而"解密失败保住密文"这条只有在 load 时才会发生。
    val slot = PrefSpecs.keyedSourceKeys.firstOrNull() ?: "key.finnhub"
    val slot2 = PrefSpecs.keyedSourceKeys.getOrNull(1) ?: slot
    val disk = InMemoryPrefsStore()

    // ① 老版本明文（迁移源）
    disk.putString(slot, "legacy-plain-key-1234")
    // ② 一条"有密文但这次解不开"的值：先用内存态加密，再把内存清掉，模拟 Keystore 失效
    val orphanSealed = KeyCrypto.seal("orphan-key-5678")
    com.ceres.ui.data.MemoryKeyCipher.clear()
    disk.putString(slot2, orphanSealed)
    // ③ 其余偏好随便给个值，确认迁移不会碰非凭据键
    disk.putString("uiScale", "1.05")

    DisplayPrefs.store = disk
    DisplayPrefs.load()

    check("迁移：老明文在内存里仍可用", DisplayPrefs.keyedValues[slot] == "legacy-plain-key-1234")
    check("迁移：老明文已加密回写", KeyCrypto.isSealed(disk.getString(slot, "")) &&
        !disk.getString(slot, "").contains("legacy-plain-key-1234"))
    check("迁移：解不开的键在内存里按未配置", DisplayPrefs.keyedValues[slot2].orEmpty().isEmpty())
    check("迁移：解不开的键磁盘密文仍在", disk.getString(slot2, "") == orphanSealed)
    check("迁移不碰非凭据键", disk.getString("uiScale", "") == "1.05")


    // 也不会套出 `enc:v1:enc:v1:…` 那种双层密文
    val sealedBefore = disk.getString(slot, "")
    DisplayPrefs.save()
    DisplayPrefs.save()
    check("幂等：重复 save 密文逐字节不变", disk.getString(slot, "") == sealedBefore)
    check("幂等：不产生双层密文", !sealedBefore.removePrefix(KeyCrypto.PREFIX).startsWith("enc:"))
    check("幂等：仍能解回原文", KeyCrypto.open(sealedBefore) == "legacy-plain-key-1234")

    // 清 Key：密文必须真的消失
    DisplayPrefs.putKeyedValue(slot, "")
    check("清 Key 后磁盘为空", disk.getString(slot, "") == "")
    check("清 Key 后内存为空", DisplayPrefs.keyedValues[slot].orEmpty().isEmpty())

    // 再填一次，落盘是密文、读回是明文
    DisplayPrefs.putKeyedValue(slot, "brand-new-key-9999")
    check("重填后落盘是密文", KeyCrypto.isSealed(disk.getString(slot, "")))
    check("重填后内存是明文", DisplayPrefs.keyedValues[slot] == "brand-new-key-9999")
    check("重填后能解回原文", KeyCrypto.open(disk.getString(slot, "")) == "brand-new-key-9999")


    val leakedPlain = PrefSpecs.secretKeys.filter { k ->
        val v = disk.getString(k, "")
        v.isNotEmpty() && !KeyCrypto.isSealed(v)
    }
    check("所有凭据槽位落盘均为密文或空", leakedPlain.isEmpty(), "明文：$leakedPlain")

    // ── 7. 备份导出 ────────────────────────────────────────────────────────────
    val snapshot = DisplayPrefs.snapshot()
    val keyedLeak = snapshot.keys.filter { it.startsWith("key.") }
    check("备份导出不含 key. 槽位", keyedLeak.isEmpty(), "泄漏：$keyedLeak")
    val secretLeak = PrefSpecs.secretKeys.filter { it in snapshot.keys }
    check("备份导出不含任何 secretKeys", secretLeak.isEmpty(), "泄漏：$secretLeak")

    // ── 报告 ──────────────────────────────────────────────────────────────────
    report.appendLine()
    report.appendLine(KeyCrypto.diagnosticLine())
    report.appendLine("RESULT pass=$pass fail=$fail")
    val out = File(projectRoot(), "preview/build/key-encryption.txt")
    out.parentFile.mkdirs()
    out.writeText(report.toString())
    print(report)
}

/** 探针用的内存 PrefsStore：只记录"磁盘上到底写了什么"。 */
private class InMemoryPrefsStore : com.ceres.ui.theme.PrefsStore {
    val raw = LinkedHashMap<String, String>()
    override fun getString(key: String, def: String): String = raw[key] ?: def
    override fun getInt(key: String, def: Int): Int = raw[key]?.toIntOrNull() ?: def
    override fun getFloat(key: String, def: Float): Float = raw[key]?.toFloatOrNull() ?: def
    override fun getBool(key: String, def: Boolean): Boolean = raw[key]?.toBooleanStrictOrNull() ?: def
    override fun putString(key: String, value: String) {
        raw[key] = value
    }
    override fun putInt(key: String, value: Int) {
        raw[key] = value.toString()
    }
    override fun putFloat(key: String, value: Float) {
        raw[key] = value.toString()
    }
    override fun putBool(key: String, value: Boolean) {
        raw[key] = value.toString()
    }
}

private fun projectRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
        if (File(dir, "settings.gradle.kts").exists()) return dir
        dir = dir.parentFile
    }
    error("找不到仓库根，user.dir=${System.getProperty("user.dir")}")
}
