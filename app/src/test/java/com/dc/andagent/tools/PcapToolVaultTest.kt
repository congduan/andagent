package com.dc.andagent.tools

import android.content.Context
import com.dc.andagent.vpn.PcapCipher
import com.dc.andagent.vpn.PcapVault
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/**
 * R145③：pcap_* 直接解析加密 vault 文件（vpn-*.pcap.enc）与路径规则回归。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PcapToolVaultTest {

    /** 与 PcapVaultTest 同款可注入假 cipher（XOR + AGP1 magic + CRC32）。 */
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

    private class NullDecryptCipher : PcapCipher {
        override fun encrypt(plain: ByteArray): ByteArray = plain
        override fun decrypt(blob: ByteArray): ByteArray? = null
    }

    private lateinit var app: Context
    private lateinit var vaultDir: File
    private lateinit var originalCipher: PcapCipher

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        vaultDir = File(app.filesDir, "vpn")
        originalCipher = PcapVault.cipher
        PcapVault.cipher = FakeCipher()
    }

    @After
    fun tearDown() {
        PcapVault.cipher = originalCipher
    }

    /* ----------------------------- 路径规则 ----------------------------- */

    @Test
    fun vaultPathRulesAllowOnlyDirectEncryptedVaultFiles() {
        val ok = File(vaultDir, "vpn-20261227-020000.pcap.enc").absolutePath
        assertNull(PcapPathRules.validate(ok, vaultDir))

        // 穿越 / 非 vault 命名 / 子目录逃逸均拒绝
        assertNotNull(PcapPathRules.validate(File(vaultDir, "../secret.pcap.enc").absolutePath, vaultDir))
        assertNotNull(PcapPathRules.validate(File(vaultDir, "../x").absolutePath, vaultDir))
        assertNotNull(PcapPathRules.validate(File(vaultDir, "a.pcap").absolutePath, vaultDir))
        assertNotNull(PcapPathRules.validate(File(vaultDir, "vpn-x.txt").absolutePath, vaultDir))
        assertNotNull(PcapPathRules.validate(File(app.filesDir, "vpn/../other/vpn-x.pcap.enc").absolutePath, vaultDir))
        // 未提供 vaultDir 时不放行私有路径
        assertNotNull(PcapPathRules.validate(ok))

        // vault 子目录内同名文件拒绝（必须直接父目录 == vault）
        assertNotNull(PcapPathRules.validate(File(File(vaultDir, "sub"), "vpn-x.pcap.enc").absolutePath, vaultDir))
        // 其它私有目录里的合法命名文件拒绝
        assertNotNull(PcapPathRules.validate(File(File(app.filesDir, "other"), "vpn-x.pcap.enc").absolutePath, vaultDir))

        // 原 /sdcard 白名单行为不变
        assertNull(PcapPathRules.validate("/sdcard/Download/x.pcap"))
        assertNotNull(PcapPathRules.validate("/data/data/x.pcap"))
    }

    @Test
    fun vaultPathRulesRejectSymlinkEscapes() {
        vaultDir.mkdirs()
        val outside = File(app.filesDir, "outside")
        outside.mkdirs()
        val outsideFile = File(outside, "vpn-x.pcap.enc")
        outsideFile.writeBytes(byteArrayOf(1, 2, 3))
        val linkInsideVault = File(vaultDir, "vpn-link.pcap.enc")
        try {
            java.nio.file.Files.createSymbolicLink(linkInsideVault.toPath(), outsideFile.toPath())
        } catch (e: Exception) {
            // 宿主文件系统不支持符号链接时跳过（不作为失败）
            org.junit.Assume.assumeNoException("symlink unsupported", e)
        }
        // 文件链接逃逸：canonical 解析到 vault 外 → 拒绝
        assertNotNull(PcapPathRules.validate(linkInsideVault.absolutePath, vaultDir))

        // 目录链接逃逸：vault/escape -> outside，路径 canonical 父目录不在 vault → 拒绝
        val escapeDir = File(vaultDir, "escape")
        try {
            java.nio.file.Files.createSymbolicLink(escapeDir.toPath(), outside.toPath())
        } catch (e: Exception) {
            org.junit.Assume.assumeNoException("symlink unsupported", e)
        }
        assertNotNull(PcapPathRules.validate(File(escapeDir, "vpn-x.pcap.enc").absolutePath, vaultDir))
    }

    /* ----------------------------- 端到端 ----------------------------- */

    @Test
    fun encryptedVaultPcapIsDecryptedAndParsedByAllThreeTools() {
        val plain = buildDnsPcap("ads.example.com")
        val file = PcapVault.writeEncrypted(app, plain, "20261227-020000")

        val dns = runTool("pcap_dns", file)
        assertFalse(dns.startsWith("ERROR"))
        assertTrue("应解析出域名，实际：$dns", dns.contains("ads.example.com"))

        val summary = runTool("pcap_summary", file)
        assertFalse(summary.startsWith("ERROR"))
        assertTrue("summary packets 应为 1，实际：$summary", summary.contains("\"packets\":1"))

        val http = runTool("pcap_http", file)
        assertFalse("pcap_http 不应崩溃：$http", http.startsWith("ERROR"))
        assertTrue("HTTP 记录数应为 0，实际：$http", http.contains("\"count\":0"))
    }

    @Test
    fun decryptFailureReturnsError() {
        val file = PcapVault.writeEncrypted(app, buildDnsPcap("ads.example.com"), "20261227-020100")
        PcapVault.cipher = NullDecryptCipher()
        val out = runTool("pcap_dns", file)
        assertTrue("应报解密失败，实际：$out", out.contains("解密失败"))
    }

    @Test
    fun missingVaultFileReturnsNotExistError() {
        val missing = File(vaultDir, "vpn-missing.pcap.enc")
        val out = runTool("pcap_dns", missing)
        assertTrue("应报文件不存在，实际：$out", out.contains("文件不存在"))
    }

    @Test
    fun metadataOnlyPacketWithNoDnsPayloadYieldsZeroRecords() {
        val pkt = ipv4(udp(1234, 53, ByteArray(0)), 17, IP4_SRC, IP4_DST) // 28 字节，无 DNS 载荷
        val file = PcapVault.writeEncrypted(app, buildPcap(pkt), "20261227-020200")
        val out = runTool("pcap_dns", file)
        assertFalse("不应抛异常/报错：$out", out.startsWith("ERROR"))
        assertTrue("count 应为 0，实际：$out", out.contains("\"count\":0"))
    }

    private fun runTool(name: String, file: File): String {
        val args = buildJsonObject { put("path", file.absolutePath) }
        return runBlocking { PcapTool(name, vaultDir).execute(args as JsonObject) }
    }

    /* ----------------------------- 字节构造 ----------------------------- */

    private fun ba(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }
    private fun u16be(v: Int): ByteArray = ba((v shr 8) and 0xFF, v and 0xFF)
    private fun u16le(v: Int): ByteArray = ba(v and 0xFF, (v shr 8) and 0xFF)
    private fun u32le(v: Long): ByteArray = ba(
        (v and 0xFF).toInt(), ((v shr 8) and 0xFF).toInt(),
        ((v shr 16) and 0xFF).toInt(), ((v shr 24) and 0xFF).toInt(),
    )

    private fun cat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var p = 0
        for (b in parts) {
            b.copyInto(out, p)
            p += b.size
        }
        return out
    }

    private fun qname(domain: String): ByteArray {
        val parts = ArrayList<ByteArray>()
        for (label in domain.split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            parts.add(ba(b.size))
            parts.add(b)
        }
        parts.add(ba(0))
        return cat(*parts.toTypedArray())
    }

    private fun dnsQuery(domain: String): ByteArray =
        cat(u16be(0x1234), u16be(0x0100), u16be(1), u16be(0), u16be(0), u16be(0), qname(domain), u16be(1), u16be(1))

    private fun ipv4(payload: ByteArray, proto: Int, src: ByteArray, dst: ByteArray): ByteArray =
        cat(
            ba(0x45, 0x00), u16be(20 + payload.size), u16be(0), u16be(0), ba(0x40, proto),
            u16be(0), src, dst, payload,
        )

    private fun udp(sport: Int, dport: Int, payload: ByteArray): ByteArray =
        cat(u16be(sport), u16be(dport), u16be(8 + payload.size), u16be(0), payload)

    private fun buildPcap(vararg packets: ByteArray): ByteArray {
        val parts = ArrayList<ByteArray>()
        // pcap 全局头（LE，snaplen 65535，LINKTYPE_RAW=101）
        parts.add(
            cat(
                ba(0xd4, 0xc3, 0xb2, 0xa1), u16le(2), u16le(4),
                u32le(0), u32le(0), u32le(65535), u32le(101),
            ),
        )
        packets.forEachIndexed { i, p ->
            parts.add(cat(u32le(1L + i), u32le(0), u32le(p.size.toLong()), u32le(p.size.toLong()), p))
        }
        return cat(*parts.toTypedArray())
    }

    private fun buildDnsPcap(domain: String): ByteArray {
        val pkt = ipv4(udp(1234, 53, dnsQuery(domain)), 17, IP4_SRC, IP4_DST)
        return buildPcap(pkt)
    }

    private companion object {
        val IP4_SRC = byteArrayOf(192.toByte(), 168.toByte(), 1, 10)
        val IP4_DST = byteArrayOf(10, 0, 0, 20)
    }
}
