package dev.antty.ssh

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 用 Android Keystore 里的 AES-256-GCM 密钥加密 SSH 私钥（2026-12-21 用户定）。密钥不出 Keystore、不要求解锁
 * （会话守护要在后台重连），备份 / 拷走数据目录也解不开。格式：版本 1 字节 + IV 长度 1 字节 + IV + 密文（含 tag）。
 */
class KeystoreCipher(private val alias: String = ALIAS) : KeyCipher {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        val body = c.doFinal(plain)
        return ByteBuffer.allocate(2 + iv.size + body.size).put(VERSION).put(iv.size.toByte()).put(iv).put(body).array()
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        require(sealed.size > 2 && sealed[0] == VERSION) { "bad key file" }
        val ivLen = sealed[1].toInt() and 0xFF
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 2, ivLen))
        return c.doFinal(sealed, 2 + ivLen, sealed.size - 2 - ivLen)
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS = "antty_ssh_keys"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val VERSION: Byte = 1
    }
}
