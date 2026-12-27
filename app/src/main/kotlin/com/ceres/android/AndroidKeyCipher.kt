package com.ceres.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.ceres.ui.data.KeyCipher
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec


class AndroidKeyCipher(
    private val alias: String = DEFAULT_ALIAS,
) : KeyCipher {

    override val label: String get() = "Android Keystore · AES-256-GCM（密钥不出设备）"

    override fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + body.size)
        iv.copyInto(packed, 0)
        body.copyInto(packed, iv.size)
        "aes:" + Base64.encodeToString(packed, Base64.NO_WRAP)
    }.getOrNull()

    override fun decrypt(body: String): String? = runCatching {
        require(body.startsWith("aes:")) { "不是本实现的密文" }
        val packed = Base64.decode(body.removePrefix("aes:"), Base64.NO_WRAP)
        // 12 字节 IV + 至少 16 字节 tag：短于此就是被截断的坏数据，直接失败（返回 null，不抛）
        require(packed.size > IV_BYTES + TAG_BYTES) { "密文长度不合法：${packed.size}" }
        val iv = packed.copyOfRange(0, IV_BYTES)
        val payload = packed.copyOfRange(IV_BYTES, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BYTES * 8, iv))
        String(cipher.doFinal(payload), Charsets.UTF_8)
    }.getOrNull()

    /** 取（必要时生成）Keystore 里的 AES 密钥。生成失败由调用方 `runCatching` 兜住。 */
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {

        const val DEFAULT_ALIAS: String = "ceres-credential-v1"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
    }
}
