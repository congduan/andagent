package com.dc.andagent.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** R153: Lume 固件集解析规则（纯 JVM，涵盖 flash_args/推断/zip/单文件/头校验/上限/重叠）。 */
class LumeFirmwareTest {
    private fun espImage(size: Int = 1024, flashSizeNibble: Int = 4): ByteArray =
        ByteArray(size) { 0x11.toByte() }.also {
            it[0] = 0xE9.toByte()
            it[3] = (flashSizeNibble shl 4).toByte()
        }

    private fun partTable(size: Int = 512): ByteArray =
        ByteArray(size) { 0xFF.toByte() }.also {
            it[0] = 0xAA.toByte()
            it[1] = 0x50.toByte()
        }

    private fun otaData(size: Int = 128): ByteArray = ByteArray(size) { 0xFF.toByte() }

    private fun flashArgs(size: String = "16MB"): String = """
        --flash_mode dio --flash_freq 80m --flash_size $size
        0x10000 lume.bin
        0x0 bootloader.bin
        0x8000 partition-table.bin
        0x910000 ota_data_initial.bin
    """.trimIndent()

    private fun standardEntries() = listOf(
        "bootloader.bin" to espImage(2048),
        "partition-table.bin" to partTable(),
        "lume.bin" to espImage(4096),
        "ota_data_initial.bin" to otaData(),
        "flash_args" to flashArgs().toByteArray(),
    )

    private fun expectError(block: () -> Unit): String {
        try {
            block()
        } catch (e: LumeFirmwareException) {
            return e.message ?: ""
        }
        fail("期望抛出 LumeFirmwareException")
        return ""
    }

    private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun flashArgsParsesOffsetsIgnoresOptionsAndReadsFlashSize() {
        val r = LumeFirmware.parse(standardEntries())
        assertEquals("flash_args", r.source)
        assertEquals(listOf(0, 0x8000, 0x10000, 0x910000), r.images.map { it.offset })
        assertEquals(listOf("bootloader.bin", "partition-table.bin", "lume.bin", "ota_data_initial.bin"),
            r.images.map { it.name })
        assertEquals(2048 + 512 + 4096 + 128, r.totalBytes)
        assertEquals(16 * 1024 * 1024, r.flashSizeFromArgs)
        assertFalse(r.appOnly)
        assertTrue(r.warnings.isEmpty())
    }

    @Test fun flashArgsMissingFilesAreListed() {
        val entries = listOf("bootloader.bin" to espImage(), "flash_args" to flashArgs().toByteArray())
        val msg = expectError { LumeFirmware.parse(entries) }
        assertTrue(msg.contains("partition-table.bin"))
        assertTrue(msg.contains("lume.bin"))
        assertTrue(msg.contains("ota_data_initial.bin"))
    }

    @Test fun flashArgsFlashSizeVariantsAndUnparseable() {
        val base = standardEntries().filter { it.first != "flash_args" }
        assertEquals(8 * 1024 * 1024, LumeFirmware.parse(base + ("flash_args" to flashArgs("8MB").toByteArray())).flashSizeFromArgs)
        assertEquals(4 * 1024 * 1024, LumeFirmware.parse(base + ("flash_args" to flashArgs("4MB").toByteArray())).flashSizeFromArgs)
        assertNull(LumeFirmware.parse(base + ("flash_args" to flashArgs("??").toByteArray())).flashSizeFromArgs)
    }

    @Test fun inferredByKnownFilenamesWithoutFlashArgs() {
        val r = LumeFirmware.parse(standardEntries().filter { it.first != "flash_args" })
        assertEquals("inferred", r.source)
        assertEquals(listOf(0, 0x8000, 0x10000, 0x910000), r.images.map { it.offset })
        assertFalse(r.appOnly)
        // 下划线别名与 README 等无关文本文件不影响
        val alias = LumeFirmware.parse(listOf(
            "bootloader.bin" to espImage(),
            "partition_table.bin" to partTable(),
            "lume.bin" to espImage(),
            "README-flash.txt" to "hello".toByteArray(),
        ))
        assertEquals(listOf(0, 0x8000, 0x10000), alias.images.map { it.offset })
    }

    @Test fun singleLumeBinIsAppOnlyWithWarning() {
        val r = LumeFirmware.parse(listOf("lume.bin" to espImage()))
        assertEquals("single_bin", r.source)
        assertTrue(r.appOnly)
        assertEquals(listOf(0x10000), r.images.map { it.offset })
        assertTrue(r.warnings.any { it.contains("仅应用镜像") && it.contains("bootloader") })
    }

    @Test fun singleUnknownBinOrUnknownBinInSetErrors() {
        val single = expectError { LumeFirmware.parse(listOf("mystery.bin" to espImage())) }
        assertTrue(single.contains("mystery.bin"))
        assertTrue(single.contains("确定烧录偏移"))
        val mixed = expectError { LumeFirmware.parse(listOf(
            "bootloader.bin" to espImage(), "weird.bin" to espImage())) }
        assertTrue(mixed.contains("weird.bin"))
        assertTrue(mixed.contains("bootloader.bin"))
    }

    @Test fun headerMagicValidationWithFileNameAndActualBytes() {
        val badBoot = byteArrayOf(0x12, 0x34, 0x56, 0x78) + ByteArray(100)
        val e1 = expectError { LumeFirmware.parse(listOf("bootloader.bin" to badBoot)) }
        assertTrue(e1.contains("bootloader.bin") && e1.contains("0xE9") && e1.contains("0x12"))

        val badPart = byteArrayOf(0xAA.toByte(), 0x00, 0x00, 0x00) + ByteArray(100)
        val e2 = expectError { LumeFirmware.parse(listOf("partition-table.bin" to badPart)) }
        assertTrue(e2.contains("partition-table.bin") && e2.contains("0xAA 0x50") && e2.contains("0x00"))

        val badApp = byteArrayOf(0x00, 0x00, 0x00, 0x00) + ByteArray(100)
        val e3 = expectError { LumeFirmware.parse(listOf("lume.bin" to badApp)) }
        assertTrue(e3.contains("lume.bin") && e3.contains("0xE9"))

        // flash_args 自定义名字映射到 0x0 / 0x10000 仍按偏移校验头
        val e4 = expectError { LumeFirmware.parse(listOf(
            "custom.bin" to badBoot,
            "flash_args" to "--flash_size 16MB\n0x0 custom.bin".toByteArray())) }
        assertTrue(e4.contains("custom.bin"))

        // ota_data_initial.bin 不校验头
        val ok = LumeFirmware.parse(listOf("ota_data_initial.bin" to otaData()))
        assertEquals(listOf(0x910000), ok.images.map { it.offset })
    }

    @Test fun sizeLimitsAndOverlap() {
        val big = espImage(8 * 1024 * 1024 + 1)
        assertTrue(expectError { LumeFirmware.parse(listOf("lume.bin" to big)) }.contains("8MB"))

        // 两张 8MB 镜像 + 分区表，总 >16MB
        val e = expectError { LumeFirmware.parse(listOf(
            "lume.bin" to espImage(8 * 1024 * 1024),
            "bootloader.bin" to espImage(8 * 1024 * 1024),
            "partition-table.bin" to partTable())) }
        assertTrue(e.contains("16MB"))

        val overlap = expectError { LumeFirmware.parse(listOf(
            "bootloader.bin" to espImage(0x9000),
            "partition-table.bin" to partTable())) }
        assertTrue(overlap.contains("重叠"))
    }

    @Test fun zipParsingIgnoresDirsMacosAndHiddenAndReadme() {
        val zip = zipOf(listOf(
            "lume-firmware-123-2_16/" to ByteArray(0),
            "lume-firmware-123-2_16/bootloader.bin" to espImage(1024),
            "lume-firmware-123-2_16/partition-table.bin" to partTable(),
            "lume-firmware-123-2_16/lume.bin" to espImage(2048),
            "lume-firmware-123-2_16/ota_data_initial.bin" to otaData(),
            "lume-firmware-123-2_16/flash_args" to flashArgs().toByteArray(),
            "lume-firmware-123-2_16/README-flash.txt" to "readme".toByteArray(),
            "__MACOSX/._bootloader.bin" to byteArrayOf(1, 2, 3),
            ".DS_Store" to byteArrayOf(4, 5, 6),
        ))
        assertTrue(LumeFirmware.isZip(zip))
        assertFalse(LumeFirmware.isZip(byteArrayOf(1, 2, 3, 4)))
        val r = LumeFirmware.parseZip(zip)
        assertEquals("flash_args", r.source)
        assertEquals(listOf("bootloader.bin", "partition-table.bin", "lume.bin", "ota_data_initial.bin"),
            r.images.map { it.name })
        assertEquals(16 * 1024 * 1024, r.flashSizeFromArgs)
    }

    @Test fun zipDuplicateBasenameDifferentContentErrors() {
        val zip = zipOf(listOf(
            "a/lume.bin" to espImage(1024),
            "b/lume.bin" to espImage(2048),
        ))
        assertTrue(expectError { LumeFirmware.parseZip(zip) }.contains("同名但内容不同"))
    }

    @Test fun zipEntryLimitAndNonZip() {
        val many = (0..16).map { "f$it.txt" to byteArrayOf(1) }
        assertTrue(expectError { LumeFirmware.parseZip(zipOf(many)) }.contains("16"))
        assertTrue(expectError { LumeFirmware.parseZip(byteArrayOf(1, 2, 3, 4)) }.contains("ZIP"))
    }

    @Test fun singleMergedBinFlashesAtZeroWithFullSetSemantics() {
        val merged = espImage(4096)
        val r = LumeFirmware.parse(listOf("esp32-adb-host-merged.bin" to merged))
        assertEquals("merged_bin", r.source)
        assertFalse(r.appOnly)
        assertEquals(1, r.images.size)
        assertEquals("esp32-adb-host-merged.bin", r.images[0].name)
        assertEquals(0x0, r.images[0].offset)
        assertTrue(r.warnings.any { it.contains("0x0") })

        // 合并镜像也要过 ESP image 头校验（文本/错文件不能刷进 0x0）
        val bad = expectError { LumeFirmware.parse(listOf("x-merged.bin" to "not an image".toByteArray())) }
        assertTrue(bad.contains("0xE9"))
    }

    @Test fun basenameStripsBothSlashes() {
        val r = LumeFirmware.parse(listOf(
            "dir\\sub\\bootloader.bin" to espImage(),
            "dir/sub/lume.bin" to espImage(),
        ))
        assertEquals(listOf("bootloader.bin", "lume.bin"), r.images.map { it.name })
        assertEquals("inferred", r.source)
    }
}
