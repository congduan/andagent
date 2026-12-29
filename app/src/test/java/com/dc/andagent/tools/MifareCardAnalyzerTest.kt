package com.dc.andagent.tools

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MifareCardAnalyzerTest {

    /* ------------------------------ helpers ------------------------------ */

    private fun factoryTrailer(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0xFF.toByte(), 0x07, 0x80.toByte(),
        0x69,
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
    )

    private fun trailerWithAccess(a: Int, b: Int, c: Int): ByteArray = ByteArray(16) { i ->
        when (i) {
            in 0..5 -> 0xFF.toByte()
            6 -> a.toByte()
            7 -> b.toByte()
            8 -> c.toByte()
            9 -> 0x69
            else -> 0xFF.toByte()
        }
    }

    private fun valueBlock(value: Int, addr: Int): ByteArray {
        val v = byteArrayOf(
            (value and 0xff).toByte(),
            ((value ushr 8) and 0xff).toByte(),
            ((value ushr 16) and 0xff).toByte(),
            ((value ushr 24) and 0xff).toByte(),
        )
        val nv = ByteArray(4) { (v[it].toInt() and 0xff xor 0xff).toByte() }
        val a = addr.toByte()
        val na = (addr xor 0xff).toByte()
        return v + nv + v + byteArrayOf(a, na, a, na)
    }

    private fun factoryImage(size: Int): ByteArray {
        val geo = MifareLayout.geometryFor(size)!!
        val image = ByteArray(size)
        for (s in 0 until geo.sectorCount) {
            val trailerBlock = MifareLayout.sectorToBlock(s) + MifareLayout.blockCountInSector(s) - 1
            factoryTrailer().copyInto(image, trailerBlock * 16)
        }
        return image
    }

    private fun imageWithUid(uid: ByteArray = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())): ByteArray {
        val image = factoryImage(1024)
        uid.copyInto(image, 0)
        var bcc = 0
        for (b in uid) bcc = bcc xor (b.toInt() and 0xff)
        image[4] = bcc.toByte()
        // 4-byte NUID layout: SAK=08, ATQA=04 00 (stored order).
        image[5] = 0x08
        image[6] = 0x04
        image[7] = 0x00
        return image
    }

    private fun successJson(
        image: ByteArray,
        includeData: Boolean = true,
        sector: Int? = null,
    ): kotlinx.serialization.json.JsonObject {
        val r = MifareCardAnalyzer.analyze(image, includeData, sector)
        assertTrue("expected success, got $r", r is MifareAnalyzeResult.Success)
        return (r as MifareAnalyzeResult.Success).json
    }

    private fun failureReason(image: ByteArray, sector: Int? = null): String {
        val r = MifareCardAnalyzer.analyze(image, true, sector)
        assertTrue("expected failure, got $r", r is MifareAnalyzeResult.Failure)
        return (r as MifareAnalyzeResult.Failure).reason
    }

    private fun jobj(el: kotlinx.serialization.json.JsonElement?): kotlinx.serialization.json.JsonObject =
        el as kotlinx.serialization.json.JsonObject

    private fun jarr(el: kotlinx.serialization.json.JsonElement?): kotlinx.serialization.json.JsonArray =
        el as kotlinx.serialization.json.JsonArray

    private fun jstr(el: kotlinx.serialization.json.JsonElement?): String =
        (el as kotlinx.serialization.json.JsonPrimitive).content

    private fun jint(el: kotlinx.serialization.json.JsonElement?): Int = jstr(el).toInt()

    private fun jbool(el: kotlinx.serialization.json.JsonElement?): Boolean {
        val p = el as? kotlinx.serialization.json.JsonPrimitive
            ?: throw AssertionError("expected JSON boolean, got $el")
        if (p.isString || (p.content != "true" && p.content != "false")) {
            throw AssertionError("expected JSON boolean, got $el")
        }
        return p.content == "true"
    }

    private fun isJNull(el: kotlinx.serialization.json.JsonElement?): Boolean =
        el is kotlinx.serialization.json.JsonNull

    /* ------------------------- 1. layout geometry ------------------------ */

    @Test
    fun geometryForValidAndInvalidSizes() {
        val g1k = MifareLayout.geometryFor(1024)
        assertNotNull(g1k)
        assertEquals("MIFARE Classic 1K", g1k!!.cardType)
        assertEquals(16, g1k.sectorCount)
        assertEquals(64, g1k.blockCount)

        val g2k = MifareLayout.geometryFor(2048)
        assertNotNull(g2k)
        assertEquals("MIFARE Classic 2K", g2k!!.cardType)
        assertEquals(32, g2k.sectorCount)
        assertEquals(128, g2k.blockCount)

        val g4k = MifareLayout.geometryFor(4096)
        assertNotNull(g4k)
        assertEquals("MIFARE Classic 4K", g4k!!.cardType)
        assertEquals(40, g4k.sectorCount)
        assertEquals(256, g4k.blockCount)

        for (bad in listOf(0, 512, 1023, 3072, 4097)) {
            assertNull("size $bad should be rejected", MifareLayout.geometryFor(bad))
        }
    }

    @Test
    fun blockCountAndSectorBlockMapping() {
        assertEquals(4, MifareLayout.blockCountInSector(0))
        assertEquals(4, MifareLayout.blockCountInSector(31))
        assertEquals(16, MifareLayout.blockCountInSector(32))
        assertEquals(16, MifareLayout.blockCountInSector(39))

        assertEquals(0, MifareLayout.sectorToBlock(0))
        assertEquals(124, MifareLayout.sectorToBlock(31))
        assertEquals(128, MifareLayout.sectorToBlock(32))
        assertEquals(240, MifareLayout.sectorToBlock(39))

        assertNull(MifareLayout.sectorOfBlock(-1))
        assertNull(MifareLayout.sectorOfBlock(256))
        assertEquals(0, MifareLayout.sectorOfBlock(0))
        assertEquals(31, MifareLayout.sectorOfBlock(124))
        assertEquals(32, MifareLayout.sectorOfBlock(128))
        assertEquals(39, MifareLayout.sectorOfBlock(240))
        assertEquals(39, MifareLayout.sectorOfBlock(255))
    }

    @Test
    fun sectorToBlockAndSectorOfBlockAreInverseForAllSizes() {
        for (size in listOf(1024, 2048, 4096)) {
            val geo = MifareLayout.geometryFor(size)!!
            var seen = 0
            for (s in 0 until geo.sectorCount) {
                val bc = MifareLayout.blockCountInSector(s)
                val first = MifareLayout.sectorToBlock(s)
                for (b in 0 until bc) {
                    val abs = first + b
                    assertEquals("size $size block $abs", s, MifareLayout.sectorOfBlock(abs))
                    seen++
                }
            }
            assertEquals(geo.blockCount, seen)
            assertEquals(geo.blockCount * 16, size)
        }
    }

    /* ------------------------- 2. access bits ---------------------------- */

    @Test
    fun parseFactoryTrailerAccessBits() {
        val parsed = MifareAccess.parseTrailerAccess(factoryTrailer())
        assertNotNull(parsed)
        assertEquals(4, parsed!!.size)
        for (i in 0..2) {
            assertEquals(MifareAccess.AccessBits(0, 0, 0), parsed[i])
            assertEquals("000", parsed[i].key)
        }
        assertEquals(MifareAccess.AccessBits(0, 0, 1), parsed[3])
        assertEquals("001", parsed[3].key)
    }

    @Test
    fun parseTrailerRejectsComplementMismatch() {
        val badByte8 = factoryTrailer().also { it[8] = 0x81.toByte() }
        assertNull(MifareAccess.parseTrailerAccess(badByte8))

        val badByte6 = factoryTrailer().also { it[6] = 0x7F }
        assertNull(MifareAccess.parseTrailerAccess(badByte6))

        // Wrong length is rejected as well.
        assertNull(MifareAccess.parseTrailerAccess(ByteArray(15)))
        assertNull(MifareAccess.parseTrailerAccess(ByteArray(16)))
    }

    @Test
    fun parseFactoryTrailerRejectsEverySingleBitFlip() {
        // Factory trailer access bytes FF 07 80: flip each of the 12 stored
        // original/complement bit pairs (all 24 bits across bytes 6..8) and the
        // complement self-check must fail every time.
        for (byteIndex in 6..8) {
            for (bit in 0..7) {
                val trailer = factoryTrailer()
                trailer[byteIndex] = (trailer[byteIndex].toInt() xor (1 shl bit)).toByte()
                assertNull(
                    "byte $byteIndex bit $bit should break complement check",
                    MifareAccess.parseTrailerAccess(trailer),
                )
            }
        }
    }

    @Test
    fun parseConstructedDataBlock010Trailer() {
        // Derivation for data block 0 = 010 and trailer = 001 (blocks 1,2 = 000):
        //   C1_3..C1_0 = 0000 -> byte7 high nibble = 0x0, ~C1 nibble -> byte6 low nibble = 0xF
        //   C2_3..C2_0 = 0001 -> byte8 low nibble = 0x1, ~C2 nibble -> byte6 high nibble = 0xE
        //   C3_3..C3_0 = 1000 -> byte8 high nibble = 0x8, ~C3 nibble -> byte7 low nibble = 0x7
        // Resulting access-bit bytes (bytes 6..8): EF 07 81
        val trailer = trailerWithAccess(0xEF, 0x07, 0x81)
        val parsed = MifareAccess.parseTrailerAccess(trailer)
        assertNotNull(parsed)
        assertEquals(4, parsed!!.size)
        assertEquals("010", parsed[0].key)
        assertEquals("000", parsed[1].key)
        assertEquals("000", parsed[2].key)
        assertEquals("001", parsed[3].key)
    }

    @Test
    fun parseLargeSectorTrailerExpandsGroups() {
        // Asymmetric access bytes BD 27 84 derivation:
        //   groups (C1C2C3): g0=000, g1=100, g2=010, g3=001
        //   C1_3..C1_0 = 0010 -> byte7 high nibble 2, ~C1 = 1101 -> byte6 low nibble D
        //   C2_3..C2_0 = 0100 -> byte8 low nibble 4, ~C2 = 1011 -> byte6 high nibble B => byte6=BD
        //   C3_3..C3_0 = 1000 -> byte8 high nibble 8, ~C3 = 0111 -> byte7 low nibble 7 => byte7=27
        //   byte8 = C3 nibble 8 | C2 nibble 4 => 84
        val trailer = trailerWithAccess(0xBD, 0x27, 0x84)
        val parsed = MifareAccess.parseTrailerAccess(trailer, 16)
        assertNotNull(parsed)
        assertEquals(16, parsed!!.size)
        // 4K large sector: blocks 0-4 group 0, 5-9 group 1, 10-14 group 2, block 15 is trailer.
        for (i in 0..4) assertEquals("000", parsed[i].key)
        for (i in 5..9) assertEquals("100", parsed[i].key)
        for (i in 10..14) assertEquals("010", parsed[i].key)
        assertEquals("001", parsed[15].key)
        // Trailer 001 allows reading Key B (Table 7), so Key B is not usable for auth.
        assertTrue(MifareAccess.trailerAccess(parsed[15]).keyBReadable)
        assertNull(MifareAccess.parseTrailerAccess(trailer, 8))
    }

    /* ------------------------- 3. data access ---------------------------- */

    @Test
    fun dataAccessMatchesAllEightTableRows() {
        fun check(c1: Int, c2: Int, c3: Int, read: String, write: String, inc: String, dec: String, app: String) {
            val a = MifareAccess.dataAccess(MifareAccess.AccessBits(c1, c2, c3))
            assertEquals(read, a.read)
            assertEquals(write, a.write)
            assertEquals(inc, a.increment)
            assertEquals(dec, a.decrement)
            assertEquals(app, a.application)
        }
        check(0, 0, 0, "key_ab", "key_ab", "key_ab", "key_ab", "transport")
        check(0, 1, 0, "key_ab", "never", "never", "never", "read_write")
        check(1, 0, 0, "key_ab", "key_b", "never", "never", "read_write")
        check(1, 1, 0, "key_ab", "key_b", "key_b", "key_ab", "value")
        check(0, 0, 1, "key_ab", "never", "never", "key_ab", "value")
        check(0, 1, 1, "key_b", "key_b", "never", "never", "read_write")
        check(1, 0, 1, "key_b", "never", "never", "never", "read_write")
        check(1, 1, 1, "never", "never", "never", "never", "read_write")
    }

    /* ------------------------- 4. trailer access ------------------------- */

    @Test
    fun trailerAccessMatchesAllEightTableRows() {
        fun check(
            c1: Int, c2: Int, c3: Int,
            kaR: String, kaW: String, abR: String, abW: String, kbR: String, kbW: String,
            kbReadable: Boolean, transport: Boolean,
        ) {
            val t = MifareAccess.trailerAccess(MifareAccess.AccessBits(c1, c2, c3))
            assertEquals(kaR, t.keyARead)
            assertEquals(kaW, t.keyAWrite)
            assertEquals(abR, t.accessBitsRead)
            assertEquals(abW, t.accessBitsWrite)
            assertEquals(kbR, t.keyBRead)
            assertEquals(kbW, t.keyBWrite)
            assertEquals(kbReadable, t.keyBReadable)
            assertEquals(transport, t.isTransportTrailer)
        }
        check(0, 0, 0, "never", "key_a", "key_a", "never", "key_a", "key_a", true, false)
        check(0, 1, 0, "never", "never", "key_a", "never", "key_a", "never", true, false)
        check(1, 0, 0, "never", "key_b", "key_ab", "never", "never", "key_b", false, false)
        check(1, 1, 0, "never", "never", "key_ab", "never", "never", "never", false, false)
        check(0, 0, 1, "never", "key_a", "key_a", "key_a", "key_a", "key_a", true, true)
        check(0, 1, 1, "never", "key_b", "key_ab", "key_b", "never", "key_b", false, false)
        check(1, 0, 1, "never", "never", "key_ab", "key_b", "never", "never", false, false)
        check(1, 1, 1, "never", "never", "key_ab", "never", "never", "never", false, false)
    }

    /* ------------------------- 5. value blocks --------------------------- */

    @Test
    fun valueBlockParsesValidCandidate() {
        val vb = MifareValueBlock.parse(valueBlock(1000, 5))
        assertNotNull(vb)
        assertEquals(1000, vb!!.value)
        assertEquals(5, vb.addr)
        assertTrue(vb.valid)
    }

    @Test
    fun valueBlockDetectsBrokenRedundancy() {
        val brokenValueCopy = valueBlock(1000, 5).also { it[8] = 0x00 }
        val vb1 = MifareValueBlock.parse(brokenValueCopy)
        assertNotNull(vb1)
        assertFalse(vb1!!.valid)

        val brokenAddr = valueBlock(1000, 5).also { it[14] = 0x00 }
        val vb2 = MifareValueBlock.parse(brokenAddr)
        assertNotNull(vb2)
        assertFalse(vb2!!.valid)
    }

    @Test
    fun valueBlockRejectsNonCandidate() {
        assertNull(MifareValueBlock.parse(ByteArray(16)))
        val nonCandidate = ByteArray(16).also { it[0] = 1 }
        assertNull(MifareValueBlock.parse(nonCandidate))
    }

    @Test
    fun valueBlockSignedBoundaryIsNegativeOne() {
        // 0xFFFFFFFF is -1 as a signed Int; this is the spec's signed behavior.
        val vb = MifareValueBlock.parse(valueBlock(-1, 5))
        assertNotNull(vb)
        assertEquals(-1, vb!!.value)
        assertEquals(5, vb.addr)
        assertTrue(vb.valid)
    }

    /* ------------------------- 6. analyze 1024 --------------------------- */

    @Test
    fun analyzeFactory1024Image() {
        val root = successJson(imageWithUid())
        assertEquals(1024, jint(root["sizeBytes"]))
        assertEquals("MIFARE Classic 1K", jstr(root["cardType"]))
        assertEquals(16, jint(root["sectorCount"]))
        assertEquals(64, jint(root["blockCount"]))
        assertEquals("DEADBEEF", jstr(root["uid"]))
        assertTrue(jbool(root["bccValid"]))
        assertTrue(jbool(root["includeData"]))
        assertTrue(isJNull(root["sectorFilter"]))

        val summary = jobj(root["sectorSummary"])
        assertEquals(16, jint(summary["total"]))
        assertEquals(16, jint(summary["trailersValid"]))
        assertEquals(0, jint(summary["trailersInvalid"]))
        assertEquals(16, jint(summary["transportConfigSectors"]))
        assertEquals(0, jint(summary["allZeroSectors"]))
        assertEquals(0, jint(summary["sectorsWithValueBlocks"]))

        val sectors = jarr(root["sectors"])
        assertEquals(16, sectors.size)
        val s0 = jobj(sectors[0])
        assertEquals("FF0780", jstr(s0["accessBitsHex"]))
        assertTrue(jbool(s0["trailerValid"]))
        assertTrue(jbool(s0["transportConfig"]))
        assertEquals("FFFFFFFFFFFF", jstr(s0["keyA"]))
        assertEquals("FFFFFFFFFFFF", jstr(s0["keyB"]))
        assertEquals(3, jarr(s0["dataBlocks"]).size)
    }

    @Test
    fun analyzeInvalidBccKeeps4ByteLayoutAndReportsBccInvalid() {
        val image = imageWithUid()
        image[4] = (image[4].toInt() xor 0x01).toByte()
        val root = successJson(image)
        // Layout is decided by ATQA/SAK markers only, so a wrong stored BCC must still
        // yield the 4-byte layout with bccValid=false instead of collapsing to unknown.
        assertEquals("4byte", jstr(root["uidLayout"]))
        assertEquals("DEADBEEF", jstr(root["uid"]))
        assertFalse(jbool(root["bccValid"]))
        assertEquals("08", jstr(root["sak"]))
        assertEquals("0400", jstr(root["atqa"]))
    }

    @Test
    fun uidLayoutAmbiguousMarkersReturnUnknown() {
        val image = factoryImage(1024)
        // Both 4-byte markers (byte5=08, bytes6..7=04 00) and 7-byte markers
        // (byte8=08, bytes9..10=44 00) are present -> must stay ambiguous.
        byteArrayOf(
            0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00,
            0x08, 0x44, 0x00,
        ).copyInto(image, 0)
        val root = successJson(image)
        assertEquals("unknown", jstr(root["uidLayout"]))
        assertTrue(isJNull(root["uid"]))
        assertTrue(isJNull(root["bccValid"]))
        assertTrue(isJNull(root["sak"]))
        assertTrue(isJNull(root["atqa"]))
    }

    @Test
    fun analyzeExtractsSnippetsValueBlocksAndInvalidTrailer() {
        val image = imageWithUid()
        // Sector 2 block 0 (absolute block 8): printable ASCII.
        "DOOR-2024".toByteArray(Charsets.US_ASCII).copyInto(image, 8 * 16)
        // Sector 3 block 1 (absolute block 13): valid value block.
        valueBlock(1000, 5).copyInto(image, 13 * 16)
        // Sector 5 trailer: break the access-bit complement (byte8 0x80 -> 0x81).
        val s5Trailer = 5 * 4 + 3
        image[s5Trailer * 16 + 8] = 0x81.toByte()

        val root = successJson(image)
        val summary = jobj(root["sectorSummary"])
        assertEquals(15, jint(summary["trailersValid"]))
        assertEquals(1, jint(summary["trailersInvalid"]))
        assertEquals(15, jint(summary["transportConfigSectors"]))
        assertEquals(1, jint(summary["sectorsWithValueBlocks"]))

        val snippets = jarr(root["textSnippets"])
        val door = snippets.map { jobj(it) }.firstOrNull { jstr(it["text"]) == "DOOR-2024" }
        assertNotNull("DOOR-2024 snippet missing", door)
        assertEquals(2, jint(door!!["sector"]))
        assertEquals(8, jint(door["block"]))

        val vbs = jarr(root["valueBlocks"])
        assertEquals(1, vbs.size)
        val vb = jobj(vbs[0])
        assertEquals(3, jint(vb["sector"]))
        assertEquals(13, jint(vb["block"]))
        assertEquals(1000, jint(vb["value"]))
        assertEquals(5, jint(vb["addr"]))
        assertTrue(jbool(vb["valid"]))

        val sectors = jarr(root["sectors"])
        val s5 = jobj(sectors[5])
        assertFalse(jbool(s5["trailerValid"]))
        assertEquals("FF0781", jstr(s5["accessBitsHex"]))
        assertTrue(isJNull(s5["trailerAccess"]))
        assertFalse(jbool(s5["transportConfig"]))
        val s5Blocks = jarr(s5["dataBlocks"])
        assertEquals(3, s5Blocks.size)
        for (el in s5Blocks) {
            val db = jobj(el)
            assertTrue(isJNull(db["c1c2c3"]))
            assertTrue(isJNull(db["read"]))
            assertTrue(isJNull(db["write"]))
            assertTrue(isJNull(db["increment"]))
            assertTrue(isJNull(db["decrement"]))
            assertTrue(isJNull(db["application"]))
        }
    }

    /* ------------------------- 7. analyze 4096 --------------------------- */

    @Test
    fun analyze4096LargeSectorsAndFilter() {
        val image = factoryImage(4096)
        val root = successJson(image)
        assertEquals(4096, jint(root["sizeBytes"]))
        assertEquals("MIFARE Classic 4K", jstr(root["cardType"]))
        assertEquals(40, jint(root["sectorCount"]))
        assertEquals(256, jint(root["blockCount"]))
        val sectors = jarr(root["sectors"])
        assertEquals(40, sectors.size)

        val s32 = jobj(sectors[32])
        assertEquals(32, jint(s32["sector"]))
        assertEquals(128, jint(s32["firstBlock"]))
        assertEquals(16, jint(s32["blockCount"]))
        assertEquals(15, jarr(s32["dataBlocks"]).size)
        // Trailer of sector 32 is block 143 and was installed by factoryImage().
        assertTrue(jbool(s32["trailerValid"]))
        assertTrue(jbool(s32["transportConfig"]))
        val trailerBytes = image.copyOfRange(143 * 16, 143 * 16 + 16)
        assertArrayEquals(factoryTrailer(), trailerBytes)

        val filtered = successJson(image, true, 33)
        assertEquals(33, jint(filtered["sectorFilter"]))
        val one = jarr(filtered["sectors"])
        assertEquals(1, one.size)
        val s33 = jobj(one[0])
        assertEquals(33, jint(s33["sector"]))
        assertEquals(144, jint(s33["firstBlock"]))
        assertEquals(16, jint(s33["blockCount"]))
        assertEquals(1, jint(jobj(filtered["sectorSummary"])["total"]))

        val reason = failureReason(image, 40)
        assertTrue(reason.contains("sector 越界（0..39）"))
        val neg = failureReason(image, -1)
        assertTrue(neg.contains("sector 越界（0..39）"))
    }

    /* ------------------------- 8. includeData false ---------------------- */

    @Test
    fun includeDataFalseOmitsHexAndAscii() {
        val root = successJson(imageWithUid(), includeData = false)
        assertFalse(jbool(root["includeData"]))
        for (sectorEl in jarr(root["sectors"])) {
            for (dbEl in jarr(jobj(sectorEl)["dataBlocks"])) {
                val db = jobj(dbEl)
                assertFalse("hex key should be absent", db.containsKey("hex"))
                assertFalse("ascii key should be absent", db.containsKey("ascii"))
            }
        }
    }

    /* ------------------------- 9. invalid size --------------------------- */

    @Test
    fun analyzeRejectsInvalidSize() {
        val reason = failureReason(ByteArray(512))
        assertTrue(reason.contains("镜像大小必须是 1024/2048/4096 字节，当前 512 字节"))
    }

    /* ------------------------- 10. all-zero image ------------------------ */

    @Test
    fun analyzeAllZeroImageCountsInvalidTrailers() {
        // All-zero trailers have access bytes 00 00 00: every stored bit's
        // complement is also 0, so the original/complement self-check fails
        // for all 12 bits -> every trailer is invalid.
        val root = successJson(ByteArray(1024))
        assertEquals(16, jint(root["sectorCount"]))
        val summary = jobj(root["sectorSummary"])
        assertEquals(16, jint(summary["total"]))
        assertEquals(16, jint(summary["allZeroSectors"]))
        assertEquals(0, jint(summary["trailersValid"]))
        assertEquals(16, jint(summary["trailersInvalid"]))
        assertEquals(0, jint(summary["transportConfigSectors"]))
        assertEquals("unknown", jstr(root["uidLayout"]))
        assertTrue(isJNull(root["uid"]))
        assertTrue(isJNull(root["bccValid"]))
        assertTrue(isJNull(root["sak"]))
        assertTrue(isJNull(root["atqa"]))
    }

    /* --------------------- 11. UID layout & block 0 ---------------------- */

    @Test
    fun uidLayout4ByteFixture() {
        val root = successJson(imageWithUid())
        assertEquals("4byte", jstr(root["uidLayout"]))
        assertEquals("DEADBEEF", jstr(root["uid"]))
        assertTrue(jbool(root["bccValid"]))
        assertEquals("08", jstr(root["sak"]))
        assertEquals("0400", jstr(root["atqa"]))
    }

    @Test
    fun uidLayout7ByteFixture() {
        val image = factoryImage(1024)
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66).copyInto(image, 0)
        image[7] = 0x00 // BCC for 7-byte layout is not validated
        image[8] = 0x08
        image[9] = 0x44
        image[10] = 0x00
        val root = successJson(image)
        assertEquals("7byte", jstr(root["uidLayout"]))
        assertEquals("04112233445566", jstr(root["uid"]))
        assertTrue(isJNull(root["bccValid"]))
        assertEquals("08", jstr(root["sak"]))
        assertEquals("4400", jstr(root["atqa"]))
    }

    @Test
    fun uidLayoutUnknownFixture() {
        val root = successJson(ByteArray(1024))
        assertEquals("unknown", jstr(root["uidLayout"]))
        assertTrue(isJNull(root["uid"]))
        assertTrue(isJNull(root["bccValid"]))
        assertTrue(isJNull(root["sak"]))
        assertTrue(isJNull(root["atqa"]))
    }

    @Test
    fun manufacturerBlockIsReadOnlyAndExcludedFromValueAndText() {
        val image = imageWithUid()
        // Put printable ASCII in bytes 8..15 of block 0 (unused by 4-byte layout).
        "HIDDEN!!".toByteArray(Charsets.US_ASCII).copyInto(image, 8)
        val root = successJson(image)
        val sectors = jarr(root["sectors"])
        val s0 = jobj(sectors[0])
        val block0 = jobj(jarr(s0["dataBlocks"])[0])
        assertEquals(0, jint(block0["block"]))
        assertTrue(jbool(block0["manufacturerBlock"]))
        assertTrue(isJNull(block0["c1c2c3"]))
        assertTrue(isJNull(block0["read"]))
        assertEquals("never", jstr(block0["write"]))
        assertEquals("never", jstr(block0["increment"]))
        assertEquals("never", jstr(block0["decrement"]))
        assertEquals("manufacturer", jstr(block0["application"]))
        assertTrue(isJNull(block0["valueBlock"]))
        assertEquals("DEADBEEF", jstr(block0["hex"]).substring(0, 8))
        assertEquals("HIDDEN!!".toByteArray(Charsets.US_ASCII).let { bytesToHex(it) }, jstr(block0["hex"]).substring(16))

        // Other data blocks are not manufacturer blocks.
        val block1 = jobj(jarr(s0["dataBlocks"])[1])
        assertFalse(jbool(block1["manufacturerBlock"]))

        // Block 0 is never extracted as a text snippet.
        for (el in jarr(root["textSnippets"])) {
            val snippet = jobj(el)
            assertTrue(jint(snippet["block"]) != 0)
            assertFalse(jstr(snippet["text"]).contains("HIDDEN"))
        }

        // Block 0 is never listed as a value block even if it has a value-block shape.
        val vbImage = ByteArray(1024)
        valueBlock(1000, 5).copyInto(vbImage, 0)
        val vbRoot = successJson(vbImage)
        assertEquals(0, jarr(vbRoot["valueBlocks"]).size)
        val vbBlock0 = jobj(jarr(jobj(jarr(vbRoot["sectors"])[0])["dataBlocks"])[0])
        assertTrue(jbool(vbBlock0["manufacturerBlock"]))
        assertTrue(isJNull(vbBlock0["valueBlock"]))
        assertTrue(vbRoot.toString().contains(MifareCardAnalyzer.MANUFACTURER_BLOCK_NOTE))
    }

    @Test
    fun textSnippetsDeduplicateAndCapAtThirty() {
        // Duplicate text in two blocks produces a single snippet.
        val dupImage = imageWithUid()
        "DUPTEXT1".toByteArray(Charsets.US_ASCII).copyInto(dupImage, 4 * 16)
        "DUPTEXT1".toByteArray(Charsets.US_ASCII).copyInto(dupImage, 8 * 16)
        val dupRoot = successJson(dupImage)
        val dupSnippets = jarr(dupRoot["textSnippets"]).map { jobj(it) }
        assertEquals(1, dupSnippets.count { jstr(it["text"]) == "DUPTEXT1" })

        // >30 distinct ASCII segments must be capped at 30.
        val capImage = imageWithUid()
        var seg = 0
        var absBlock = 1
        while (seg <= 35) {
            val sector = MifareLayout.sectorOfBlock(absBlock)!!
            val trailerBlock = MifareLayout.sectorToBlock(sector) + MifareLayout.blockCountInSector(sector) - 1
            if (absBlock == 0 || absBlock == trailerBlock) {
                absBlock++
                continue
            }
            val block = ByteArray(16)
            val first = "T%05d".format(seg++).toByteArray(Charsets.US_ASCII)
            val second = "T%05d".format(seg++).toByteArray(Charsets.US_ASCII)
            first.copyInto(block, 0)
            second.copyInto(block, 8)
            block.copyInto(capImage, absBlock * 16)
            absBlock++
        }
        val capRoot = successJson(capImage)
        assertEquals(30, jarr(capRoot["textSnippets"]).size)
    }

    /* --------------------- 12. Key B footnote folding -------------------- */

    @Test
    fun keyBUsableForAuthAndEffectivePermissions() {
        // Factory trailer (FF 07 80): data blocks 000, trailer 001 -> keyB readable,
        // so Key B cannot authenticate; data block 000 key_ab folds to key_a.
        val base = successJson(imageWithUid())
        val s1 = jobj(jarr(base["sectors"])[1])
        assertTrue(jbool(s1["trailerAccess"]?.let { jobj(it)["keyBReadable"] }))
        assertFalse(jbool(s1["keyBUsableForAuth"]))
        val s1Block = jobj(jarr(s1["dataBlocks"])[0])
        assertEquals("000", jstr(s1Block["c1c2c3"]))
        assertEquals("key_a", jstr(s1Block["read"]))
        assertEquals("key_a", jstr(s1Block["write"]))
        assertEquals("key_a", jstr(s1Block["increment"]))
        assertEquals("key_a", jstr(s1Block["decrement"]))
        assertEquals("transport", jstr(s1Block["application"]))
        assertTrue(base.toString().contains(MifareCardAnalyzer.KEY_B_FOOTNOTE_NOTE))

        // Trailer 001 + data 100: F8 77 80 (derivation below).
        //   groups g0..g2=100, g3=001
        //   C1_3..C1_0 = 0111 -> byte7 high 7, ~C1 = 1000 -> byte6 low 8
        //   C2_3..C2_0 = 0000 -> byte8 low 0, ~C2 = 1111 -> byte6 high F => byte6=F8
        //   C3_3..C3_0 = 1000 -> byte8 high 8, ~C3 = 0111 -> byte7 low 7 => byte7=77
        //   byte8 = 80
        val foldImage = imageWithUid()
        trailerWithAccess(0xF8, 0x77, 0x80).copyInto(foldImage, 7 * 16)
        val foldRoot = successJson(foldImage)
        val fs1 = jobj(jarr(foldRoot["sectors"])[1])
        assertFalse(jbool(fs1["keyBUsableForAuth"]))
        val fBlock = jobj(jarr(fs1["dataBlocks"])[0])
        assertEquals("100", jstr(fBlock["c1c2c3"]))
        assertEquals("key_a", jstr(fBlock["read"]))
        assertEquals("never", jstr(fBlock["write"]))
        assertEquals("never", jstr(fBlock["increment"]))
        assertEquals("never", jstr(fBlock["decrement"]))
        assertEquals("read_write", jstr(fBlock["application"]))

        // Trailer 100 (keyB not readable) -> keyBUsableForAuth=true; data 100 keeps key_b.
        // All groups 100 => F0 FF 00:
        //   C1 all 1 -> byte7 high F, ~C1 = 0 -> byte6 low 0
        //   C2 all 0 -> byte8 low 0, ~C2 = F -> byte6 high F => byte6=F0
        //   C3 all 0 -> byte8 high 0, ~C3 = F -> byte7 low F => byte7=FF, byte8=00
        val noFoldImage = imageWithUid()
        trailerWithAccess(0xF0, 0xFF, 0x00).copyInto(noFoldImage, 7 * 16)
        val noFoldRoot = successJson(noFoldImage)
        val ns1 = jobj(jarr(noFoldRoot["sectors"])[1])
        assertTrue(jbool(ns1["keyBUsableForAuth"]))
        val nBlock = jobj(jarr(ns1["dataBlocks"])[0])
        assertEquals("100", jstr(nBlock["c1c2c3"]))
        assertEquals("key_ab", jstr(nBlock["read"]))
        assertEquals("key_b", jstr(nBlock["write"]))
        assertEquals("never", jstr(nBlock["increment"]))
        assertEquals("never", jstr(nBlock["decrement"]))
        assertEquals("read_write", jstr(nBlock["application"]))

        // F7 8F 00: trailer group 3 = 100 (keyB not readable), data groups 0..2 = 000.
        //   C1_3..C1_0 = 1000 -> byte7 high 8, ~C1 = 0111 -> byte6 low 7
        //   C2 all 0 -> byte8 low 0, ~C2 = F -> byte6 high F => byte6=F7
        //   C3 all 0 -> byte8 high 0, ~C3 = F -> byte7 low F => byte7=8F, byte8=00
        val trailerOnlyImage = imageWithUid()
        trailerWithAccess(0xF7, 0x8F, 0x00).copyInto(trailerOnlyImage, 7 * 16)
        val tRoot = successJson(trailerOnlyImage)
        val ts1 = jobj(jarr(tRoot["sectors"])[1])
        assertTrue(jbool(ts1["keyBUsableForAuth"]))
        val tBlock = jobj(jarr(ts1["dataBlocks"])[0])
        assertEquals("000", jstr(tBlock["c1c2c3"]))
        assertEquals("key_ab", jstr(tBlock["write"]))
    }

    /* ------------------------- 13. JSON contract ------------------------- */

    @Test
    fun jsonContainsLimitsComplianceAndHceConclusion() {
        val root = successJson(imageWithUid())
        val limits = jarr(root["limits"])
        assertEquals(7, limits.size)
        assertEquals(
            "只解析本地镜像文件，不连卡、不认证、不写卡；dump 时认证失败的扇区在镜像里是 0x00，与真正的空白扇区无法区分。",
            jstr(limits[0]),
        )
        assertEquals(
            "仅可用于自己拥有的卡或获授权的安全测试：MIFARE Classic 的 Crypto-1 已被破解，禁止用于未授权卡片。",
            jstr(limits[6]),
        )
        assertEquals(
            "仅用于自有卡或获授权的安全测试：MIFARE Classic 的 Crypto-1 已被破解，禁止用于未授权卡片。",
            jstr(root["compliance"]),
        )
        val hce = jobj(root["hceEmulation"])
        assertFalse(jbool(hce["possible"]))
        assertEquals("not_iso_dep", jstr(hce["reason"]))
        assertEquals("MIFARE Classic (ISO 14443-3A, Crypto-1)", jstr(hce["cardInterface"]))

        val raw = MifareCardAnalyzer.analyzeJson(imageWithUid())
        assertNotNull(raw)
        for (limit in MifareCardAnalyzer.LIMITS) {
            assertTrue("JSON missing limit: $limit", raw!!.contains(limit))
        }
        assertTrue(raw!!.contains(MifareCardAnalyzer.COMPLIANCE))
        assertTrue(raw.contains("\"possible\":false"))
        assertTrue(raw.contains("\"reason\":\"not_iso_dep\""))
    }
}
