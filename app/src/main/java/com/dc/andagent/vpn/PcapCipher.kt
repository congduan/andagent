package com.dc.andagent.vpn

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * pcap 落盘加密接口。
 *
 * [encrypt] 返回自描述二进制载荷；[decrypt] 对损坏/不可解密数据一律返回 null，
 * 永不抛异常。
 */
interface PcapCipher {
    fun encrypt(plain: ByteArray): ByteArray

    fun decrypt(blob: ByteArray): ByteArray?
}

/**
 * AndroidKeyStore AES-256-GCM 实现，独立 alias（不复用 kv 的密钥）。
 *
 * 二进制格式：`[magic "AGP1" 4B][IV 12B][ciphertext（含 16B GCM tag）]`。
 */
class KeystorePcapCipher(private val alias: String = ALIAS) : PcapCipher {

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        require(iv.size == IV_LEN) { "unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plain)
        val out = ByteArray(MAGIC.size + IV_LEN + ciphertext.size)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        System.arraycopy(iv, 0, out, MAGIC.size, IV_LEN)
        System.arraycopy(ciphertext, 0, out, MAGIC.size + IV_LEN, ciphertext.size)
        return out
    }

    override fun decrypt(blob: ByteArray): ByteArray? {
        return try {
            if (blob.size < MAGIC.size + IV_LEN + GCM_TAG_BYTES) return null
            for (i in MAGIC.indices) {
                if (blob[i] != MAGIC[i]) return null
            }
            val iv = blob.copyOfRange(MAGIC.size, MAGIC.size + IV_LEN)
            val ciphertext = blob.copyOfRange(MAGIC.size + IV_LEN, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (_: Throwable) {
            null
        }
    }

    /** 取 alias 对应密钥，首次使用时创建；进程级锁 + 二次检查防并发建键竞态。 */
    private fun key(): SecretKey = synchronized(KEY_LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val ALIAS = "andagent_vpn_pcap"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val IV_LEN = 12
        private val MAGIC = byteArrayOf(0x41, 0x47, 0x50, 0x31) // "AGP1"

        /** 进程级建键锁（见 [key]）。 */
        private val KEY_LOCK = Any()
    }
}
