package com.dc.andagent.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Pure-JVM structural analyzer for MIFARE Classic dump images (1024/2048/4096 bytes).
 *
 * No Android framework dependency: operates on a local image byte array only.
 * Access-bit decoding follows NXP MF1S50YYX_V1 datasheet Table 7/Table 8.
 *
 * Compliance: MIFARE Classic Crypto-1 is broken; use only on cards you own or
 * authorized security tests.
 */

/** Card geometry helpers for MIFARE Classic 1K/2K/4K images. */
object MifareLayout {
    data class Geometry(
        val cardType: String,
        val sectorCount: Int,
        val blockCount: Int,
        val sizeBytes: Int,
    )

    fun geometryFor(sizeBytes: Int): Geometry? = when (sizeBytes) {
        1024 -> Geometry("MIFARE Classic 1K", 16, 64, 1024)
        2048 -> Geometry("MIFARE Classic 2K", 32, 128, 2048)
        4096 -> Geometry("MIFARE Classic 4K", 40, 256, 4096)
        else -> null
    }

    fun blockCountInSector(sector: Int): Int = when (sector) {
        in 0..31 -> 4
        in 32..39 -> 16
        else -> 0
    }

    fun sectorToBlock(sector: Int): Int = when (sector) {
        in 0..31 -> sector * 4
        in 32..39 -> 128 + (sector - 32) * 16
        else -> -1
    }

    fun sectorOfBlock(block: Int): Int? = when (block) {
        in 0..127 -> block / 4
        in 128..255 -> 32 + (block - 128) / 16
        else -> null
    }
}

/** Sector trailer access bits (C1C2C3) and NXP Table 7/Table 8 permission decoding. */
object MifareAccess {
    data class AccessBits(val c1: Int, val c2: Int, val c3: Int) {
        /** C1C2C3 order, e.g. "010". */
        val key: String get() = "$c1$c2$c3"
    }

    data class DataAccess(
        val read: String,
        val write: String,
        val increment: String,
        val decrement: String,
        val application: String,
    )

    data class TrailerAccess(
        val keyARead: String,
        val keyAWrite: String,
        val accessBitsRead: String,
        val accessBitsWrite: String,
        val keyBRead: String,
        val keyBWrite: String,
        val keyBReadable: Boolean,
        val isTransportTrailer: Boolean,
    )

    private const val NEVER = "never"
    private const val KEY_A = "key_a"
    private const val KEY_B = "key_b"
    private const val KEY_AB = "key_ab"

    /**
     * Parse the 3 access-bit bytes of a sector trailer (bytes 6..8).
     *
     * Storage layout (bit7..bit0):
     *  byte6 = ~C2_3 ~C2_2 ~C2_1 ~C2_0  ~C1_3 ~C1_2 ~C1_1 ~C1_0
     *  byte7 =  C1_3  C1_2  C1_1  C1_0  ~C3_3 ~C3_2 ~C3_1 ~C3_0
     *  byte8 =  C3_3  C3_2  C3_1  C3_0   C2_3  C2_2  C2_1  C2_0
     *
     * Every bit must be stored together with its complement; any mismatch
     * (which would permanently lock the sector on a real card) returns null.
     * Returns [blockCount] entries (4 or 16); index i maps to sector block i,
     * and the last entry is the trailer's own access condition.
     */
    fun parseTrailerAccess(trailer: ByteArray, blockCount: Int = 4): List<AccessBits>? {
        if (trailer.size != 16) return null
        if (blockCount != 4 && blockCount != 16) return null
        val b6 = trailer[6].toInt() and 0xff
        val b7 = trailer[7].toInt() and 0xff
        val b8 = trailer[8].toInt() and 0xff
        val groups = ArrayList<AccessBits>(4)
        for (g in 0..3) {
            val c1 = (b7 ushr (4 + g)) and 1
            val nc1 = (b6 ushr g) and 1
            if ((c1 xor 1) != nc1) return null
            val c2 = (b8 ushr g) and 1
            val nc2 = (b6 ushr (4 + g)) and 1
            if ((c2 xor 1) != nc2) return null
            val c3 = (b8 ushr (4 + g)) and 1
            val nc3 = (b7 ushr g) and 1
            if ((c3 xor 1) != nc3) return null
            groups.add(AccessBits(c1, c2, c3))
        }
        if (blockCount == 4) return groups
        // 4K large sector: blocks 0-4 share group 0, 5-9 group 1, 10-14 group 2, 15 group 3.
        return List(16) { i ->
            val group = when {
                i < 5 -> 0
                i < 10 -> 1
                i < 15 -> 2
                else -> 3
            }
            groups[group]
        }
    }

    /** NXP MF1S50YYX_V1 Table 8: data-block permissions for each C1C2C3. */
    fun dataAccess(b: AccessBits): DataAccess = when (b.key) {
        "000" -> DataAccess(KEY_AB, KEY_AB, KEY_AB, KEY_AB, "transport")
        "010" -> DataAccess(KEY_AB, NEVER, NEVER, NEVER, "read_write")
        "100" -> DataAccess(KEY_AB, KEY_B, NEVER, NEVER, "read_write")
        "110" -> DataAccess(KEY_AB, KEY_B, KEY_B, KEY_AB, "value")
        "001" -> DataAccess(KEY_AB, NEVER, NEVER, KEY_AB, "value")
        "011" -> DataAccess(KEY_B, KEY_B, NEVER, NEVER, "read_write")
        "101" -> DataAccess(KEY_B, NEVER, NEVER, NEVER, "read_write")
        "111" -> DataAccess(NEVER, NEVER, NEVER, NEVER, "read_write")
        else -> DataAccess(NEVER, NEVER, NEVER, NEVER, "read_write")
    }

    /**
     * NXP Table 8 footnote [1]: when the sector trailer allows reading Key B
     * (Table 7 trailer rows 000/010/001), Key B cannot be used for authentication.
     * Fold that into effective data-block permissions: key_b -> never, key_ab -> key_a.
     * The application label stays the raw Table 8 row.
     */
    fun effectiveDataAccess(access: DataAccess, keyBReadable: Boolean): DataAccess {
        if (!keyBReadable) return access
        fun fold(v: String): String = when (v) {
            KEY_B -> NEVER
            KEY_AB -> KEY_A
            else -> v
        }
        return DataAccess(
            read = fold(access.read),
            write = fold(access.write),
            increment = fold(access.increment),
            decrement = fold(access.decrement),
            application = access.application,
        )
    }

    /** NXP MF1S50YYX_V1 Table 7: sector trailer permissions for each C1C2C3. */
    fun trailerAccess(b: AccessBits): TrailerAccess = when (b.key) {
        "000" -> TrailerAccess(NEVER, KEY_A, KEY_A, NEVER, KEY_A, KEY_A, true, false)
        "010" -> TrailerAccess(NEVER, NEVER, KEY_A, NEVER, KEY_A, NEVER, true, false)
        "100" -> TrailerAccess(NEVER, KEY_B, KEY_AB, NEVER, NEVER, KEY_B, false, false)
        "110" -> TrailerAccess(NEVER, NEVER, KEY_AB, NEVER, NEVER, NEVER, false, false)
        "001" -> TrailerAccess(NEVER, KEY_A, KEY_A, KEY_A, KEY_A, KEY_A, true, true)
        "011" -> TrailerAccess(NEVER, KEY_B, KEY_AB, KEY_B, NEVER, KEY_B, false, false)
        "101" -> TrailerAccess(NEVER, NEVER, KEY_AB, KEY_B, NEVER, NEVER, false, false)
        "111" -> TrailerAccess(NEVER, NEVER, KEY_AB, NEVER, NEVER, NEVER, false, false)
        else -> TrailerAccess(NEVER, NEVER, NEVER, NEVER, NEVER, NEVER, false, false)
    }
}

/** Structural heuristic for MIFARE value blocks. */
object MifareValueBlock {
    data class ValueBlock(val value: Int, val addr: Int, val valid: Boolean)

    /**
     * Layout: value(4 LE) ~value(4) value(4) addr(1) ~addr(1) addr(1) ~addr(1).
     * Returns null when bytes 4..7 are not the exact bitwise complement of 0..3
     * (not a value-block candidate). Candidates with broken redundancy checks
     * return valid=false.
     */
    fun parse(block: ByteArray): ValueBlock? {
        if (block.size != 16) return null
        for (i in 0..3) {
            val v = block[i].toInt() and 0xff
            val nv = block[4 + i].toInt() and 0xff
            if (nv != (v xor 0xff)) return null
        }
        val value = (block[0].toInt() and 0xff) or
            ((block[1].toInt() and 0xff) shl 8) or
            ((block[2].toInt() and 0xff) shl 16) or
            ((block[3].toInt() and 0xff) shl 24)
        val addr = block[12].toInt() and 0xff
        var valid = true
        for (i in 0..3) {
            if (block[8 + i] != block[i]) valid = false
        }
        if (block[14] != block[12]) valid = false
        if (block[13].toInt() and 0xff != (addr xor 0xff)) valid = false
        if (block[15].toInt() and 0xff != (addr xor 0xff)) valid = false
        return ValueBlock(value, addr, valid)
    }
}

sealed class MifareAnalyzeResult {
    data class Success(val json: JsonObject) : MifareAnalyzeResult()
    data class Failure(val reason: String) : MifareAnalyzeResult()
}

/** Full-image analyzer producing a deterministic JSON report. */
object MifareCardAnalyzer {
    const val COMPLIANCE =
        "仅用于自有卡或获授权的安全测试：MIFARE Classic 的 Crypto-1 已被破解，禁止用于未授权卡片。"

    val LIMITS: List<String> = listOf(
        "只解析本地镜像文件，不连卡、不认证、不写卡；dump 时认证失败的扇区在镜像里是 0x00，与真正的空白扇区无法区分。",
        "仅支持 1024/2048/4096 字节的 MIFARE Classic 1K/2K/4K 镜像（16/32/40 扇区），其它大小或卡型（MINI、Ultralight、Plus、DESFire）不适用。",
        "访问位解读依据 NXP MF1S50YYX_V1 数据手册 Table 7/Table 8；反码校验失败只如实报 invalid，卡上真实存在格式非法的访问位会永久锁死该扇区；UID 布局只按 ATQA/SAK 位置判别，4 字节 / 7 字节两组标记同时匹配或都不匹配时 uidLayout 记为 unknown（7 字节 UID 的 BCC 本工具不校验，bccValid 为 null）",
        "值块识别是结构启发式（value/~value/value/addr/~addr/addr/~addr），不保证代表余额，也不识别任何厂商自定义数据格式。",
        "文本片段只提取可打印 ASCII（≥4 字符），不尝试 GBK/UTF-8/UTF-16 解码，也不推断门禁/考勤系统归属。",
        "Android 的 HostApduService（HCE）只能模拟 ISO 14443-4（ISO-DEP）卡片，MIFARE Classic 用 Crypto-1 认证无法用该接口模拟；本工具不提供写卡、克隆或模拟能力。",
        "仅可用于自己拥有的卡或获授权的安全测试：MIFARE Classic 的 Crypto-1 已被破解，禁止用于未授权卡片。",
    )

    private const val HCE_EXPLANATION =
        "Android 的 HostApduService（HCE）只能模拟 ISO 14443-4（ISO-DEP）卡片，MIFARE Classic 走 Crypto-1 专有指令，系统没有提供 Classic 卡模拟接口，因此无法用该接口模拟该卡。"
    private const val HCE_SUGGESTION =
        "若门禁读头支持 ISO-DEP/APDU 可走 ISO-DEP 通道，本工具不提供任何写卡/克隆/模拟能力。"

    const val MANUFACTURER_BLOCK_NOTE =
        "块 0（厂商块）出厂写保护、只读，不受访问位影响；其 dataBlocks 项按只读处理（read 为 null 表示需扇区认证后读取、不推断可用哪把 key；write/increment/decrement 恒 never、application=manufacturer），不参与值块与文本片段识别。"
    const val KEY_B_FOOTNOTE_NOTE =
        "数据块的 read/write/increment/decrement 是已按 NXP Table 8 脚注折算的有效权限（尾块允许读 Key B 时 Key B 不能用于认证，key_b→never、key_ab→key_a）；c1c2c3 与 application 仍是 Table 8 原始行；keyBUsableForAuth 标明该扇区 Key B 能否用于认证。"
    const val KEY_BYTES_NOTE =
        "扇区 trailer 的 keyA/keyB 是镜像里的原始字节：不可读时为 0x00 或为读回值，不代表真实密钥。"

    /**
     * Deterministically classify block 0's UID layout from the ATQA/SAK marker
     * positions only. The stored BCC (byte 4) is deliberately NOT part of the
     * layout test: a 4-byte layout whose BCC is wrong must still report
     * uidLayout=4byte with bccValid=false instead of collapsing to unknown.
     *  - 4-byte NUID: bytes0..3=UID, byte4=BCC, byte5=SAK (08/18), bytes6..7=ATQA (04/02 00).
     *  - 7-byte UID: bytes0..6=UID, byte7=BCC (not validated), byte8=SAK (08/18),
     *    bytes9..10=ATQA (44/42 00).
     * When both marker sets match (ambiguous) or neither matches, returns "unknown".
     */
    fun detectUidLayout(image: ByteArray): String {
        if (image.size < 11) return "unknown"
        val b = IntArray(11) { image[it].toInt() and 0xff }
        val is4 = (b[5] == 0x08 || b[5] == 0x18) &&
            b[7] == 0x00 &&
            (b[6] == 0x04 || b[6] == 0x02)
        val is7 = (b[8] == 0x08 || b[8] == 0x18) &&
            b[10] == 0x00 &&
            (b[9] == 0x44 || b[9] == 0x42)
        if (is4 && !is7) return "4byte"
        if (is7 && !is4) return "7byte"
        return "unknown"
    }

    fun effectiveDataAccess(access: MifareAccess.DataAccess, keyBReadable: Boolean): MifareAccess.DataAccess =
        MifareAccess.effectiveDataAccess(access, keyBReadable)

    fun analyze(
        image: ByteArray,
        includeData: Boolean = true,
        sectorFilter: Int? = null,
    ): MifareAnalyzeResult {
        val geo = MifareLayout.geometryFor(image.size)
            ?: return MifareAnalyzeResult.Failure(
                "镜像大小必须是 1024/2048/4096 字节，当前 ${image.size} 字节",
            )
        if (sectorFilter != null && (sectorFilter < 0 || sectorFilter >= geo.sectorCount)) {
            return MifareAnalyzeResult.Failure("sector 越界（0..${geo.sectorCount - 1}）")
        }

        val uidLayout = detectUidLayout(image)
        val uid: String? = when (uidLayout) {
            "4byte" -> bytesToHex(image.copyOfRange(0, 4))
            "7byte" -> bytesToHex(image.copyOfRange(0, 7))
            else -> null
        }
        val bccValid: Boolean? = when (uidLayout) {
            "4byte" -> {
                val bcc = (image[0].toInt() and 0xff) xor (image[1].toInt() and 0xff) xor
                    (image[2].toInt() and 0xff) xor (image[3].toInt() and 0xff)
                (image[4].toInt() and 0xff) == bcc
            }
            else -> null
        }
        val sak: String? = when (uidLayout) {
            "4byte" -> "%02X".format(image[5].toInt() and 0xff)
            "7byte" -> "%02X".format(image[8].toInt() and 0xff)
            else -> null
        }
        val atqa: String? = when (uidLayout) {
            "4byte" -> bytesToHex(image.copyOfRange(6, 8))
            "7byte" -> bytesToHex(image.copyOfRange(9, 11))
            else -> null
        }

        val sectors = if (sectorFilter != null) listOf(sectorFilter) else (0 until geo.sectorCount).toList()
        val sectorJson = ArrayList<JsonObject>(sectors.size)
        val valueBlocks = ArrayList<JsonObject>()
        val textSnippets = ArrayList<JsonObject>()
        val seenTexts = LinkedHashSet<String>()
        var trailersValid = 0
        var trailersInvalid = 0
        var transportConfigSectors = 0
        var allZeroSectors = 0
        var sectorsWithValueBlocks = 0

        for (sector in sectors) {
            val firstBlock = MifareLayout.sectorToBlock(sector)
            val bc = MifareLayout.blockCountInSector(sector)
            val trailerBlock = firstBlock + bc - 1
            val trailer = image.copyOfRange(trailerBlock * 16, trailerBlock * 16 + 16)
            val accessList = MifareAccess.parseTrailerAccess(trailer, bc)
            val trailerValid = accessList != null
            if (trailerValid) trailersValid++ else trailersInvalid++

            val accessBitsHex = bytesToHex(trailer.copyOfRange(6, 9))
            val keyA = bytesToHex(trailer.copyOfRange(0, 6))
            val keyB = bytesToHex(trailer.copyOfRange(10, 16))
            var nonZeroBytes = 0
            for (j in 0 until bc * 16) {
                if (image[firstBlock * 16 + j].toInt() != 0) nonZeroBytes++
            }
            val allZero = nonZeroBytes == 0
            if (allZero) allZeroSectors++

            val trailerBits = accessList?.get(bc - 1)
            val trailerAccess = trailerBits?.let { MifareAccess.trailerAccess(it) }
            val transportConfig = trailerValid &&
                trailerBits?.key == "001" &&
                (0 until bc - 1).all { accessList!![it].key == "000" }
            if (transportConfig) transportConfigSectors++

            var sectorValueBlocks = 0
            val dataBlocksJson = ArrayList<JsonObject>(bc - 1)
            for (i in 0 until bc - 1) {
                val absBlock = firstBlock + i
                val isManufacturer = absBlock == 0
                val blockBytes = image.copyOfRange(absBlock * 16, absBlock * 16 + 16)
                val bits = accessList?.get(i)
                val rawAccess = bits?.let { MifareAccess.dataAccess(it) }
                val vb = if (isManufacturer) null else MifareValueBlock.parse(blockBytes)
                if (vb != null) {
                    sectorValueBlocks++
                    valueBlocks.add(buildJsonObject {
                        put("sector", sector)
                        put("block", absBlock)
                        put("value", vb.value)
                        put("addr", vb.addr)
                        put("valid", vb.valid)
                    })
                }
                if (isManufacturer) {
                    dataBlocksJson.add(buildJsonObject {
                        put("block", absBlock)
                        put("manufacturerBlock", true)
                        put("c1c2c3", JsonNull)
                        put("read", JsonNull)
                        put("write", "never")
                        put("increment", "never")
                        put("decrement", "never")
                        put("application", "manufacturer")
                        put("valueBlock", JsonNull)
                        if (includeData) {
                            put("hex", bytesToHex(blockBytes))
                            put("ascii", asciiOf(blockBytes))
                        }
                    })
                } else {
                    val access = rawAccess?.let {
                        MifareAccess.effectiveDataAccess(it, trailerAccess?.keyBReadable == true)
                    }
                    dataBlocksJson.add(buildJsonObject {
                        put("block", absBlock)
                        put("manufacturerBlock", false)
                        putNullable("c1c2c3", bits?.key)
                        putNullable("read", access?.read)
                        putNullable("write", access?.write)
                        putNullable("increment", access?.increment)
                        putNullable("decrement", access?.decrement)
                        putNullable("application", rawAccess?.application)
                        if (vb == null) {
                            put("valueBlock", JsonNull)
                        } else {
                            put("valueBlock", buildJsonObject {
                                put("value", vb.value)
                                put("addr", vb.addr)
                                put("valid", vb.valid)
                            })
                        }
                        if (includeData) {
                            put("hex", bytesToHex(blockBytes))
                            put("ascii", asciiOf(blockBytes))
                        }
                    })
                    // Extract printable ASCII runs (>= 4 chars) from non-trailer, non-manufacturer data blocks.
                    val run = StringBuilder()
                    fun flushRun() {
                        if (run.length >= 4 && textSnippets.size < 30) {
                            val text = run.toString().take(48)
                            if (seenTexts.add(text)) {
                                textSnippets.add(buildJsonObject {
                                    put("sector", sector)
                                    put("block", absBlock)
                                    put("text", text)
                                })
                            }
                        }
                        run.setLength(0)
                    }
                    for (b in blockBytes) {
                        val v = b.toInt() and 0xff
                        if (v in 0x20..0x7e) run.append(v.toChar()) else flushRun()
                    }
                    flushRun()
                }
            }
            if (sectorValueBlocks > 0) sectorsWithValueBlocks++

            sectorJson.add(buildJsonObject {
                put("sector", sector)
                put("firstBlock", firstBlock)
                put("blockCount", bc)
                put("trailerValid", trailerValid)
                put("accessBitsHex", accessBitsHex)
                if (trailerAccess == null) {
                    put("trailerAccess", JsonNull)
                } else {
                    put("trailerAccess", buildJsonObject {
                        put("keyARead", trailerAccess.keyARead)
                        put("keyAWrite", trailerAccess.keyAWrite)
                        put("accessBitsRead", trailerAccess.accessBitsRead)
                        put("accessBitsWrite", trailerAccess.accessBitsWrite)
                        put("keyBRead", trailerAccess.keyBRead)
                        put("keyBWrite", trailerAccess.keyBWrite)
                        put("keyBReadable", trailerAccess.keyBReadable)
                        put("isTransportTrailer", trailerAccess.isTransportTrailer)
                    })
                }
                if (trailerValid && trailerAccess != null) {
                    put("keyBUsableForAuth", !trailerAccess.keyBReadable)
                } else {
                    put("keyBUsableForAuth", JsonNull)
                }
                put("transportConfig", transportConfig)
                put("keyA", keyA)
                put("keyB", keyB)
                put("nonZeroBytes", nonZeroBytes)
                put("valueBlockCount", sectorValueBlocks)
                putJsonArray("dataBlocks") { dataBlocksJson.forEach { add(it) } }
            })
        }

        val json = buildJsonObject {
            put("sizeBytes", geo.sizeBytes)
            put("cardType", geo.cardType)
            put("sectorCount", geo.sectorCount)
            put("blockCount", geo.blockCount)
            put("uidLayout", uidLayout)
            putNullable("uid", uid)
            put("bccValid", bccValid?.let { JsonPrimitive(it) } ?: JsonNull)
            putNullable("sak", sak)
            putNullable("atqa", atqa)
            put("includeData", includeData)
            if (sectorFilter == null) put("sectorFilter", JsonNull)
            else put("sectorFilter", JsonPrimitive(sectorFilter))
            put("sectorSummary", buildJsonObject {
                put("total", sectorJson.size)
                put("trailersValid", trailersValid)
                put("trailersInvalid", trailersInvalid)
                put("transportConfigSectors", transportConfigSectors)
                put("allZeroSectors", allZeroSectors)
                put("sectorsWithValueBlocks", sectorsWithValueBlocks)
            })
            putJsonArray("sectors") { sectorJson.forEach { add(it) } }
            putJsonArray("valueBlocks") { valueBlocks.forEach { add(it) } }
            putJsonArray("textSnippets") { textSnippets.forEach { add(it) } }
            put("hceEmulation", buildJsonObject {
                put("possible", false)
                put("cardInterface", "MIFARE Classic (ISO 14443-3A, Crypto-1)")
                put("reason", "not_iso_dep")
                put("explanation", HCE_EXPLANATION)
                put("suggestion", HCE_SUGGESTION)
            })
            putJsonArray("limits") { LIMITS.forEach { add(JsonPrimitive(it)) } }
            put("manufacturerBlockNote", MANUFACTURER_BLOCK_NOTE)
            put("keyBFootnoteNote", KEY_B_FOOTNOTE_NOTE)
            put("keyBytesNote", KEY_BYTES_NOTE)
            put("compliance", COMPLIANCE)
        }
        return MifareAnalyzeResult.Success(json)
    }

    /** Convenience entry returning the JSON string, or null on failure. */
    fun analyzeJson(
        image: ByteArray,
        includeData: Boolean = true,
        sectorFilter: Int? = null,
    ): String? = (analyze(image, includeData, sectorFilter) as? MifareAnalyzeResult.Success)?.json?.toString()

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(key: String, value: String?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}
