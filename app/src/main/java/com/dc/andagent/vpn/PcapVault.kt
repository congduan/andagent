package com.dc.andagent.vpn

import android.content.Context
import java.io.File

/**
 * pcap 私有目录加密落盘（`filesDir/vpn/vpn-<stamp>.pcap.enc`）。
 *
 * [cipher] 可在测试中替换为假实现；生产默认走 AndroidKeyStore AES-256-GCM。
 */
object PcapVault {

    @Volatile
    var cipher: PcapCipher = KeystorePcapCipher()

    fun privateDir(context: Context): File {
        val dir = File(context.filesDir, "vpn")
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IllegalStateException("无法创建目录 ${dir.absolutePath}")
        }
        if (!dir.isDirectory) {
            throw IllegalStateException("无法创建目录 ${dir.absolutePath}（已存在同名文件）")
        }
        return dir
    }

    /**
     * 写入加密 pcap；同名（同 stamp）已存在时自动改用 `-2`、`-3`… 后缀，
     * 绝不复用/覆盖已有存档（`createNewFile` 原子占位）。
     */
    fun writeEncrypted(context: Context, plain: ByteArray, stamp: String): File {
        val dir = privateDir(context)
        val blob = cipher.encrypt(plain)
        var attempt = 0
        while (true) {
            val name = if (attempt == 0) {
                "vpn-$stamp.pcap.enc"
            } else {
                "vpn-$stamp-${attempt + 1}.pcap.enc"
            }
            val file = File(dir, name)
            if (file.createNewFile()) {
                try {
                    file.writeBytes(blob)
                } catch (t: Throwable) {
                    file.delete()
                    throw t
                }
                return file
            }
            attempt++
            if (attempt > MAX_SUFFIX_ATTEMPTS) {
                throw IllegalStateException("无法分配唯一 pcap 文件名：${dir.absolutePath}")
            }
        }
    }

    fun readDecrypted(file: File): ByteArray? {
        return try {
            if (!file.isFile) return null
            cipher.decrypt(file.readBytes())
        } catch (_: Throwable) {
            null
        }
    }

    private const val MAX_SUFFIX_ATTEMPTS = 9999
}
