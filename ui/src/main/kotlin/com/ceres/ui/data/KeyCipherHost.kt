package com.ceres.ui.data

import com.ceres.data.diag.RuntimeLog


interface KeyCipher {
    /** 加密。返回**密文本体**（不含 [KeyCrypto.PREFIX] 前缀），失败返回 null。 */
    fun encrypt(plain: String): String?

    /** 解密 [encrypt] 的产物。失败返回 null。 */
    fun decrypt(body: String): String?

    /** 给人看的说明（诊断导出里会写一行，知道现在是真加密还是内存态）。 */
    val label: String
}


internal object MemoryKeyCipher : KeyCipher {
    private val box = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun encrypt(plain: String): String {
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        box[id] = plain
        return BODY_PREFIX + id
    }

    override fun decrypt(body: String): String? =
        if (body.startsWith(BODY_PREFIX)) box[body.removePrefix(BODY_PREFIX)] else null

    override val label: String get() = "内存态（不落盘明文，重启后需重填）"

    /** 内存态密文的 body 前缀，[KeyCrypto.open] 用它判断"该由谁来解"。 */
    const val BODY_PREFIX: String = "mem:"

    /** 只是给探针清场用（模拟"内存态丢失"），生产路径不会调。 */
    fun clear() = box.clear()
}

/** 宿主注入点。`app` 层在 `MainActivity.onCreate` 里装 `AndroidKeyCipher`。 */
object KeyCipherRegistry {
    @Volatile
    private var installed: KeyCipher? = null

    /** 生产实现（真机：Android Keystore；预览/探针：null）。 */
    val host: KeyCipher? get() = installed

    fun install(cipher: KeyCipher?) {
        installed = cipher
    }

    /** 实际生效的加密器：有宿主用宿主，没有就用内存态。 */
    fun effective(): KeyCipher = installed ?: MemoryKeyCipher

    /** 当前是否是真加密（诊断导出与设置页文案用；`false` 时界面不能写"已加密"）。 */
    val isHardwareBacked: Boolean get() = installed != null
}


object KeyCrypto {
    /** 版本前缀。改算法/改 IV 长度就升 v2，老值仍能按 v1 解。 */
    const val PREFIX: String = "enc:v1:"

    /** 这段文本是否已经是密文。 */
    fun isSealed(stored: String): Boolean = stored.startsWith(PREFIX)

    /**
     * 加密：明文 → `enc:v1:<body>`。
     *
     * 宿主失败时**退到内存态**（[MemoryKeyCipher]），仍不落明文；两者都失败才返回空串。
     */
    fun seal(plain: String): String {
        if (plain.isEmpty()) return ""
        val host = KeyCipherRegistry.host
        val body = host?.encrypt(plain) ?: MemoryKeyCipher.encrypt(plain)
        return if (body.isEmpty()) "" else PREFIX + body
    }

    /**
     * 解密：`enc:v1:<body>` → 明文。
     *
     * 不是密文（老版本明文）时原样返回；解密失败返回空串并记一条 `RuntimeLog`。
     * 这里的 `tag` 只是日志里的可读名（键名），不含任何密文内容。
     */
    fun open(stored: String, tag: String = ""): String {
        if (stored.isEmpty()) return ""
        if (!isSealed(stored)) return stored
        val body = stored.removePrefix(PREFIX)
        // 按 body 前缀**确定性**选解密器，不做"宿主失败再试内存"的连锁：
        // `mem:` 是内存态产物（预览/无 Keystore），只有内存能解；其余（`aes:`）是 Keystore 产物，
        // 宿主不在就**解不出来**（返回空串）。混着试会让"Keystore 坏了"看起来像"Key 还能用"，
        // 而在真机上那股"能用"的明文其实来自一个早已失效的进程内 id。
        val plain = if (body.startsWith(MemoryKeyCipher.BODY_PREFIX)) {
            MemoryKeyCipher.decrypt(body)
        } else {
            KeyCipherRegistry.host?.decrypt(body)
        }
        if (plain == null) {
            // 不崩、不把密文当 Key：返回空串，让上层显示"未配置"。
            if (RuntimeLog.enabled) {
                RuntimeLog.event(
                    kind = RuntimeLog.Kind.PREFETCH,
                    api = "crypto",
                    detail = "解密失败，按未配置处理：$tag",
                    ms = 0,
                    ok = false,
                )
            }
            return ""
        }
        return plain
    }

    /** 诊断导出用的一行说明（不含任何密钥内容）。 */
    fun diagnosticLine(): String {
        val host = KeyCipherRegistry.host
        return if (host == null) "凭据加密：未安装宿主，当前走内存态（不落盘明文）"
        else "凭据加密：已启用（${host.label}）"
    }
}
