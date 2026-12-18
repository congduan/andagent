package com.dc.andagent.glyphix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

/**
 * GlyphixArchive 的 tar.gz 解析测试：用最小 tar 写入器构造载荷，覆盖：
 *  - 普通文件/目录/nested 路径 + 可执行位
 *  - 越界条目（../、绝对路径）被拒绝
 *  - GNU longname (L) 与 PAX path (x)
 *  - CR 容器魔数判定
 */
class GlyphixArchiveTest {

    private fun tarHeader(name: String, size: Long, mode: Int = 644, type: Char = '0'): ByteArray {
        val h = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, h, 0, minOf(nameBytes.size, 100))
        String.format("%07o", mode).toByteArray().copyInto(h, 100)
        String.format("%011o", size).toByteArray().copyInto(h, 124)
        h[156] = type.code.toByte()
        "ustar".toByteArray().copyInto(h, 257)
        // checksum 留空：解析器不校验 checksum，保持与真实 tar 无关
        return h
    }

    private fun entry(name: String, data: ByteArray = ByteArray(0), mode: Int = 644, type: Char = '0'): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tarHeader(name, data.size.toLong(), mode, type))
        out.write(data)
        val pad = ((512 - (data.size % 512)) % 512)
        out.write(ByteArray(pad))
        return out.toByteArray()
    }

    private fun tarGz(vararg blocks: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { gz ->
            blocks.forEach { gz.write(it) }
            gz.write(ByteArray(1024)) // end-of-archive 两个零块
        }
        return bos.toByteArray()
    }

    @Test
    fun extractsFilesDirsAndExecutableBit() {
        val dir = Files.createTempDirectory("gx-archive-test").toFile()
        try {
            val payload = "hello-glyphix".toByteArray()
            val tgz = tarGz(
                entry("glyphix-toolchain/", type = '5'),
                entry("glyphix-toolchain/termux/", type = '5'),
                entry("glyphix-toolchain/termux/bin/proot", ByteArray(4) { 7 }, mode = 755),
                entry("glyphix-toolchain/rootfs/etc/passwd", payload),
            )
            val report = tgz.inputStream().use { GlyphixArchive.extractTarGz(it, dir) }
            assertEquals(2, report.files)
            assertTrue(File(dir, "glyphix-toolchain/rootfs/etc/passwd").readText() == "hello-glyphix")
            val bin = File(dir, "glyphix-toolchain/termux/bin/proot")
            assertTrue(bin.isFile)
            assertTrue("可执行位应恢复", bin.canExecute())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalAndAbsoluteEntries() {
        val dir = Files.createTempDirectory("gx-archive-test").toFile()
        try {
            val tgz = tarGz(
                entry("../evil.txt", "x".toByteArray()),
                entry("/abs/evil.txt", "x".toByteArray()),
                entry("glyphix-toolchain/ok.txt", "ok".toByteArray()),
            )
            val report = tgz.inputStream().use { GlyphixArchive.extractTarGz(it, dir) }
            assertEquals(1, report.files)
            assertEquals(2, report.skipped)
            assertFalse(File(dir.parentFile, "evil.txt").exists())
            assertFalse(File(dir, "abs/evil.txt").exists())
            assertTrue(File(dir, "glyphix-toolchain/ok.txt").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun supportsGnuLongNameAndPaxPath() {
        val dir = Files.createTempDirectory("gx-archive-test").toFile()
        try {
            val longName = "glyphix-toolchain/" + "a".repeat(120) + "/file.txt"
            val longNameData = (longName + "\u0000").toByteArray()
            val pax = "12 path=a/b/c\\n".toByteArray()
            val tgz = tarGz(
                entry("././@LongLink", longNameData, type = 'L'),
                entry("truncated-placeholder", "L".toByteArray()),
                entry("PaxHeaders.0/x", "25 path=glyphix-toolchain/pax.txt\n".toByteArray(), type = 'x'),
                entry("placeholder", "P2".toByteArray()),
            )
            val report = tgz.inputStream().use { GlyphixArchive.extractTarGz(it, dir) }
            assertEquals(2, report.files)
            assertTrue(File(dir, longName).isFile)
            assertTrue(File(dir, "glyphix-toolchain/pax.txt").readText() == "P2")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pkgMagicRecognisesCr() {
        assertTrue(GlyphixArchive.isPkgMagic("CR".toByteArray()))
        assertFalse(GlyphixArchive.isPkgMagic("PK".toByteArray()))
        assertFalse(GlyphixArchive.isPkgMagic(null))
        assertFalse(GlyphixArchive.isPkgMagic(ByteArray(1)))
    }
}
