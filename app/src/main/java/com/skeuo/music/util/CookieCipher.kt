package com.skeuo.music.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 登录 Cookie 的本机加密存储。
 *
 * 密文格式：`enc:v1:<base64(iv + ciphertext)>`，其中 IV 为 AndroidKeyStore
 * 在 AES/GCM 加密时生成的随机 12 字节 IV，ciphertext 末尾含 16 字节 GCM tag。
 * 密钥保存在 AndroidKeyStore（alias `skeuo-cookie-v1`），不落普通存储。
 *
 * 降级策略：Keystore 不可用（Robolectric / 旧设备 / 测试 JVM）或加解密任何一步失败时
 * 不抛异常——[encrypt] 原样返回明文，[decrypt] 原样返回入参，由调用方继续按明文兼容处理。
 * 这里不输出任何日志，避免 Cookie 内容进入排障日志。
 */
object CookieCipher {
    const val PREFIX = "enc:v1:"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "skeuo-cookie-v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8

    private val keyLock = Any()

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    /** 失败时回退明文，调用方无需 try/catch */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv ?: return plain
            if (iv.isEmpty()) return plain
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.getEncoder().encodeToString(iv + ct)
        } catch (t: Throwable) {
            plain
        }
    }

    /** 明文直接原样返回；密文解密失败时也返回原值（兼容旧明文） */
    fun decrypt(value: String): String {
        if (!isEncrypted(value)) return value
        return decryptOrNull(value) ?: value
    }

    /** 密文解密失败返回 null；非密文原样返回。供 Prefs 区分"解密失败"与"旧明文" */
    fun decryptOrNull(value: String): String? {
        if (!isEncrypted(value)) return value
        return try {
            val blob = Base64.getDecoder().decode(value.substring(PREFIX.length))
            if (blob.size <= IV_BYTES + TAG_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES)
            )
            val pt = cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
            String(pt, Charsets.UTF_8)
        } catch (t: Throwable) {
            null
        }
    }

    private fun key(): SecretKey = synchronized(keyLock) {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = ks.getKey(ALIAS, null)
        if (existing is SecretKey) return@synchronized existing
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        gen.generateKey()
    }
}
