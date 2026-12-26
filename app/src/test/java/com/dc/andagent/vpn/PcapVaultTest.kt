package com.dc.andagent.vpn

import android.content.Context
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PcapVaultTest {

    /** 可注入假 cipher：XOR 0x5A + AGP1 magic + CRC32 校验（模拟 GCM 完整性）。 */
    private class FakeCipher : PcapCipher {
        override fun encrypt(plain: ByteArray): ByteArray {
            val body = ByteArray(plain.size) { (plain[it].toInt() xor 0x5A).toByte() }
            val crc = CRC32().apply { update(body) }.value
            val out = ByteArray(MAGIC.size + body.size + 4)
            System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
            System.arraycopy(body, 0, out, MAGIC.size, body.size)
            ByteBuffer.wrap(out, MAGIC.size + body.size, 4).putInt(crc.toInt())
            return out
        }

        override fun decrypt(blob: ByteArray): ByteArray? {
            if (blob.size < MAGIC.size + 4) return null
            for (i in MAGIC.indices) if (blob[i] != MAGIC[i]) return null
            val body = blob.copyOfRange(MAGIC.size, blob.size - 4)
            val expected = ByteBuffer.wrap(blob, blob.size - 4, 4).int
            val actual = CRC32().apply { update(body) }.value.toInt()
            if (expected != actual) return null
            return ByteArray(body.size) { (body[it].toInt() xor 0x5A).toByte() }
        }

        companion object {
            private val MAGIC = byteArrayOf(0x41, 0x47, 0x50, 0x31)
        }
    }

    private lateinit var app: Context
    private lateinit var originalCipher: PcapCipher

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        originalCipher = PcapVault.cipher
        PcapVault.cipher = FakeCipher()
    }

    @After
    fun tearDown() {
        PcapVault.cipher = originalCipher
    }

    @Test
    fun privateDirIsFilesDirVpn() {
        val dir = PcapVault.privateDir(app)
        assertEquals(File(app.filesDir, "vpn"), dir)
        assertTrue(dir.isDirectory)
    }

    @Test
    fun writeEncryptedStoresCiphertextAndReadDecryptedRestoresPlain() {
        val plain = ByteArray(200) { (it % 251).toByte() }
        val file = PcapVault.writeEncrypted(app, plain, "20261227-120000")

        assertEquals(File(app.filesDir, "vpn"), file.parentFile)
        assertEquals("vpn-20261227-120000.pcap.enc", file.name)
        assertTrue(file.isFile)
        assertFalse(file.readBytes().contentEquals(plain))
        assertArrayEquals(plain, PcapVault.readDecrypted(file))
    }

    @Test
    fun readDecryptedReturnsNullForMissingFile() {
        val missing = File(File(app.filesDir, "vpn"), "nope.pcap.enc")
        assertNull(PcapVault.readDecrypted(missing))
    }

    @Test
    fun readDecryptedReturnsNullForTruncatedOrTamperedFile() {
        val plain = ByteArray(120) { (it * 3).toByte() }
        val file = PcapVault.writeEncrypted(app, plain, "stamp")
        val blob = file.readBytes()

        // 截断
        val truncated = File(File(app.filesDir, "vpn"), "truncated.pcap.enc")
        truncated.writeBytes(blob.copyOf(blob.size - 1))
        assertNull(PcapVault.readDecrypted(truncated))

        // 改 1 字节（落在密文体中间）
        val tampered = File(File(app.filesDir, "vpn"), "tampered.pcap.enc")
        val mutated = blob.copyOf()
        mutated[blob.size / 2] = (mutated[blob.size / 2].toInt() xor 0xFF).toByte()
        tampered.writeBytes(mutated)
        assertNull(PcapVault.readDecrypted(tampered))
    }

    @Test
    fun sameStampExportsNeverOverwriteEachOther() {
        val plainA = ByteArray(64) { it.toByte() }
        val plainB = ByteArray(48) { (it + 100).toByte() }
        val first = PcapVault.writeEncrypted(app, plainA, "20261227-010000")
        val second = PcapVault.writeEncrypted(app, plainB, "20261227-010000")

        assertEquals("vpn-20261227-010000.pcap.enc", first.name)
        assertEquals("vpn-20261227-010000-2.pcap.enc", second.name)
        assertTrue(first.isFile && second.isFile)
        assertArrayEquals(plainA, PcapVault.readDecrypted(first))
        assertArrayEquals(plainB, PcapVault.readDecrypted(second))
    }
}
