package com.skeuo.music.api

import android.util.Base64
import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.RSAPublicKeySpec
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 网易云 WEAPI 加密（与官方 Web 端一致）：
 *   params    = AES-CBC(AES-CBC(body, 固定密钥 NONCE), 随机密钥) -> Base64
 *   encSecKey = RSA(反转后的随机密钥) -> 十六进制
 * 全部使用 JDK/Android 自带算法实现，无需 BouncyCastle 等依赖。
 */
internal object Weapi {

    private const val NONCE = "0CoJUm6Qyw8W8jud"
    private const val IV = "0102030405060708"
    private const val PUB = "010001"
    private const val MODULUS =
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    private val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray()

    fun encrypt(text: String): Pair<String, String> {
        val secret = randomSecret()
        val once = aes(text.toByteArray(), NONCE.toByteArray(), IV.toByteArray())
        val twice = aes(once, secret.toByteArray(), IV.toByteArray())
        val params = Base64.encodeToString(twice, Base64.NO_WRAP)
        val secKey = rsa(secret.reversed(), MODULUS, PUB)
        return params to secKey
    }

    /**
     * weapi 的会话密钥是整个请求体唯一的机密（`encSecKey` 只是它的 RSA 密文）。
     * `java.util.Random` 是 48 位 LCG、种子由 nanoTime 派生，可预测 → 拿到密文的
     * 观察者能推回密钥并还原明文，手机号登录里那串密码 MD5 也就等于明文传输。
     * 必须用 SecureRandom（和 Api 里生成 csrf 用的是同一个强度）。
     */
    private val secureRandom = SecureRandom()

    private fun randomSecret(): String {
        val sb = StringBuilder(16)
        repeat(16) { sb.append(ALPHABET[secureRandom.nextInt(ALPHABET.size)]) }
        return sb.toString()
    }

    private fun aes(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    private fun rsa(text: String, modulus: String, pub: String): String {
        val spec = RSAPublicKeySpec(BigInteger(modulus, 16), BigInteger(pub, 16))
        val pk = KeyFactory.getInstance("RSA").generatePublic(spec)
        val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        c.init(Cipher.ENCRYPT_MODE, pk)
        val enc = c.doFinal(text.toByteArray())
        val sb = StringBuilder(enc.size * 2)
        for (b in enc) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[(v ushr 4) and 0xF]).append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }
}
