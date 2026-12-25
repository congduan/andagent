package com.dc.andagent.usb

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** 单个 ESP32 固件镜像：文件名、烧录偏移、原始字节。 */
data class FirmwareImage(val name: String, val offset: Int, val data: ByteArray)

/**
 * 解析后的 Lume 固件集。images 按 offset 升序；source 标明偏移来源：
 * "flash_args" | "inferred" | "single_bin"。
 */
data class LumeFirmwareSet(
    val images: List<FirmwareImage>,
    val source: String,
    val warnings: List<String>,
    val totalBytes: Int,
    val appOnly: Boolean,
    val flashSizeFromArgs: Int? = null,
)

class LumeFirmwareException(message: String) : Exception(message)

/**
 * Lume（ESP32-S3）整包固件解析，纯 JVM，无 Android import。
 * 偏移与文件约定对照 lume 发布产物 flash_args 与 UsbFlashController 固定偏移：
 * bootloader.bin→0x0、partition-table.bin→0x8000、lume.bin→0x10000、ota_data_initial.bin→0x910000。
 */
object LumeFirmware {
    const val OFFSET_BOOTLOADER = 0x0
    const val OFFSET_PARTITION_TABLE = 0x8000
    const val OFFSET_APP = 0x10000
    const val OFFSET_OTA_DATA = 0x910000

    private const val MAX_FILE_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 16 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 16
    private const val MAX_ZIP_RAW_BYTES = MAX_TOTAL_BYTES + 1024 * 1024

    private val KNOWN_OFFSETS = mapOf(
        "bootloader.bin" to OFFSET_BOOTLOADER,
        "partition-table.bin" to OFFSET_PARTITION_TABLE,
        "partition_table.bin" to OFFSET_PARTITION_TABLE,
        "lume.bin" to OFFSET_APP,
        "ota_data_initial.bin" to OFFSET_OTA_DATA,
    )

    /** ZIP 本地文件头 magic：PK\x03\x04。 */
    fun isZip(bytes: ByteArray): Boolean = bytes.size >= 4 &&
        bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
        bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()

    fun parse(entries: List<Pair<String, ByteArray>>): LumeFirmwareSet {
        val normalized = LinkedHashMap<String, ByteArray>()
        for ((rawName, bytes) in entries) {
            val name = basename(rawName)
            if (name.isEmpty() || name.startsWith(".") || name.startsWith("__MACOSX")) continue
            val prev = normalized[name]
            if (prev == null) normalized[name] = bytes
            else if (!prev.contentEquals(bytes)) {
                throw LumeFirmwareException("存在同名但内容不同的文件：$name")
            }
        }
        if (normalized.isEmpty()) throw LumeFirmwareException("未收到任何固件文件")

        val warnings = mutableListOf<String>()
        val flashArgs = normalized.entries.firstOrNull {
            it.key.equals("flash_args", ignoreCase = true) || it.key.equals("flash_args.txt", ignoreCase = true)
        }
        val (images, source, appOnly, flashSizeFromArgs) = if (flashArgs != null) {
            parseFlashArgs(String(flashArgs.value, Charsets.UTF_8), normalized, warnings)
        } else {
            infer(normalized, warnings)
        }

        var total = 0
        for (img in images) {
            if (img.data.isEmpty()) throw LumeFirmwareException("固件文件为空：${img.name}")
            if (img.data.size > MAX_FILE_BYTES) {
                throw LumeFirmwareException("固件文件超过 8MB 上限：${img.name}（${img.data.size} 字节）")
            }
            total += img.data.size
            validateHeader(img)
        }
        if (total > MAX_TOTAL_BYTES) {
            throw LumeFirmwareException("固件总大小超过 16MB 上限：$total 字节")
        }
        checkOverlaps(images)

        return LumeFirmwareSet(
            images = images.sortedBy { it.offset },
            source = source,
            warnings = warnings,
            totalBytes = total,
            appOnly = appOnly,
            flashSizeFromArgs = flashSizeFromArgs,
        )
    }

    fun parseZip(zipBytes: ByteArray): LumeFirmwareSet {
        if (!isZip(zipBytes)) throw LumeFirmwareException("不是有效的 ZIP 文件（缺少 PK\\x03\\x04 文件头）")
        val entries = ArrayList<Pair<String, ByteArray>>()
        var count = 0
        var rawTotal = 0
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                count++
                if (count > MAX_ZIP_ENTRIES) {
                    throw LumeFirmwareException("ZIP 条目超过 $MAX_ZIP_ENTRIES 个上限")
                }
                val path = entry.name.replace('\\', '/')
                val ignored = entry.isDirectory || path.split('/').any { it == "__MACOSX" || it.startsWith(".") }
                if (!ignored) {
                    val name = basename(path)
                    val allow = minOf(MAX_FILE_BYTES + 1, MAX_ZIP_RAW_BYTES - rawTotal + 1)
                    val bytes = readLimited(zis, allow, name)
                    rawTotal += bytes.size
                    if (rawTotal > MAX_ZIP_RAW_BYTES) {
                        throw LumeFirmwareException("ZIP 解压后超过 16MB 上限")
                    }
                    entries += name to bytes
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return parse(entries)
    }

    // ---------- 内部实现 ----------

    private fun basename(raw: String): String = raw.replace('\\', '/').substringAfterLast('/').trim()

    private fun readLimited(zis: ZipInputStream, limit: Int, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            if (out.size() + n > limit) {
                throw LumeFirmwareException("ZIP 内文件超过 8MB 上限：$name")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 解析 flash_args：忽略空行与 `--` 选项行，提取 --flash_size 与 `0x<hex> <name>` 映射。 */
    private fun parseFlashArgs(
        text: String,
        normalized: Map<String, ByteArray>,
        warnings: MutableList<String>,
    ): ParsedSet {
        val sizeRegex = Regex("--flash_size(?:[ =])([0-9]+)(KB|MB|GB)?", RegexOption.IGNORE_CASE)
        val lineRegex = Regex("^0x([0-9a-fA-F]+)\\s+(\\S+)\\s*$")
        var flashSize: Int? = null
        val refs = ArrayList<Pair<String, Int>>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("--")) {
                sizeRegex.find(line)?.let { m ->
                    val n = m.groupValues[1].toLongOrNull() ?: return@let
                    val unit = m.groupValues[2].uppercase()
                    val mult = when (unit) {
                        "KB" -> 1024L
                        "GB" -> 1024L * 1024 * 1024
                        else -> 1024L * 1024   // MB 或省略单位
                    }
                    val bytes = n * mult
                    flashSize = if (bytes in 1L..Int.MAX_VALUE) bytes.toInt() else null
                }
                continue
            }
            val m = lineRegex.matchEntire(line)
            if (m == null) {
                warnings += "flash_args 忽略无法解析的行：${line.take(80)}"
                continue
            }
            val offset = m.groupValues[1].toLong(16)
            if (offset > Int.MAX_VALUE) throw LumeFirmwareException("flash_args 偏移超出 32 位：$line")
            refs += basename(m.groupValues[2]) to offset.toInt()
        }
        if (refs.isEmpty()) throw LumeFirmwareException("flash_args 中没有可用的 0x<偏移> <文件名> 条目")

        val missing = ArrayList<String>()
        val images = ArrayList<FirmwareImage>()
        for ((name, offset) in refs) {
            val entry = normalized.entries.firstOrNull { it.key == name }
                ?: normalized.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            if (entry == null) missing += name
            else images += FirmwareImage(entry.key, offset, entry.value)
        }
        if (missing.isNotEmpty()) {
            throw LumeFirmwareException("flash_args 引用了未提供的文件：${missing.joinToString("、")}")
        }
        return ParsedSet(images, "flash_args", false, flashSize)
    }

    private fun infer(
        normalized: Map<String, ByteArray>,
        warnings: MutableList<String>,
    ): ParsedSet {
        val bins = normalized.filter { it.key.endsWith(".bin", ignoreCase = true) }
        if (bins.isEmpty()) throw LumeFirmwareException("未找到固件文件（.bin 或 flash_args）")
        if (bins.size == 1) {
            val entry = bins.entries.single()
            val name = entry.key
            if (name.equals("lume.bin", ignoreCase = true)) {
                warnings += "仅应用镜像：未包含 bootloader/分区表，只在已有 Lume 固件的板子上可用"
                return ParsedSet(listOf(FirmwareImage(name, OFFSET_APP, entry.value)), "single_bin", true, null)
            }
            // 合并镜像（esptool merge_bin 产出，常以 *-merged.bin 命名）：整包从 0x0 一次写入。
            if (name.endsWith(".bin", ignoreCase = true) && name.contains("merged", ignoreCase = true)) {
                warnings += "按完整合并镜像写入 0x0（含 bootloader/分区表/应用，板卡需与镜像匹配）"
                return ParsedSet(listOf(FirmwareImage(name, OFFSET_BOOTLOADER, entry.value)), "merged_bin", false, null)
            }
            if (KNOWN_OFFSETS[name.lowercase()] == null) {
                throw LumeFirmwareException(
                    "单个文件 $name 无法确定烧录偏移；请选择完整固件包或带 flash_args（认识的文件：${KNOWN_OFFSETS.keys.joinToString("、")}）")
            }
        }
        val images = ArrayList<FirmwareImage>()
        for ((name, bytes) in bins) {
            val offset = KNOWN_OFFSETS[name.lowercase()]
                ?: throw LumeFirmwareException(
                    "未知固件文件名：$name；请选择完整固件包或带 flash_args（认识的文件：${KNOWN_OFFSETS.keys.joinToString("、")}）")
            images += FirmwareImage(name, offset, bytes)
        }
        return ParsedSet(images, "inferred", false, null)
    }

    private fun validateHeader(img: FirmwareImage) {
        val b = img.data
        val hex = (0 until minOf(4, b.size)).joinToString(" ") { "0x%02x".format(b[it].toInt() and 0xff) }
        val wantsEsp = img.name.equals("bootloader.bin", true) || img.name.equals("lume.bin", true) ||
            img.offset == OFFSET_BOOTLOADER || img.offset == OFFSET_APP
        val wantsPartition = img.name.equals("partition-table.bin", true) ||
            img.name.equals("partition_table.bin", true) || img.offset == OFFSET_PARTITION_TABLE
        if (wantsEsp && (b[0].toInt() and 0xff) != 0xE9) {
            throw LumeFirmwareException("固件头校验失败：${img.name} 期望首字节 0xE9，实际 $hex")
        }
        if (wantsPartition && (b.size < 2 || (b[0].toInt() and 0xff) != 0xAA || (b[1].toInt() and 0xff) != 0x50)) {
            throw LumeFirmwareException("固件头校验失败：${img.name} 期望 0xAA 0x50，实际 $hex")
        }
    }

    private fun checkOverlaps(images: List<FirmwareImage>) {
        val sorted = images.sortedBy { it.offset }
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val cur = sorted[i]
            val end = prev.offset.toLong() + prev.data.size
            if (end > cur.offset.toLong()) {
                throw LumeFirmwareException(
                    "固件区间重叠：${prev.name} (0x${prev.offset.toString(16)}+${prev.data.size}) 与 " +
                        "${cur.name} (0x${cur.offset.toString(16)}+${cur.data.size})")
            }
        }
    }

    private data class ParsedSet(
        val images: List<FirmwareImage>,
        val source: String,
        val appOnly: Boolean,
        val flashSize: Int?,
    )
}
