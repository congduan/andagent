package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * R162：RDTech UM24C/UM25C/UM34C USB 功率计帧编解码测试。
 * 真实向量出处：sigrok wiki「RDTech UM series」。
 */
class UmMeterCodecTest {

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun assertDec(expected: String, actual: BigDecimal) {
        assertEquals("expected $expected but was ${actual.toPlainString()}", expected, actual.toPlainString())
    }

    private fun setU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 8).toByte()
        b[off + 1] = v.toByte()
    }

    private fun setU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    private inner class FrameBuilder(private val modelId: Int) {
        val buf = ByteArray(UmMeterCodec.PACKET_SIZE)
        init { setU16(buf, 0, modelId) }
        fun u16(off: Int, v: Int) = apply { setU16(buf, off, v) }
        fun u32(off: Int, v: Long) = apply { setU32(buf, off, v) }
        fun build(): ByteArray {
            if (modelId == 0x0D4C) buf[129] = UmMeterCodec.checksum(buf)!!.toByte()
            return buf.copyOf()
        }
    }

    private fun parseOk(frame: ByteArray): UmReading {
        val res = UmMeterCodec.parse(frame)
        assertTrue("expected Ok, got $res", res is UmMeterCodec.ParseResult.Ok)
        return (res as UmMeterCodec.ParseResult.Ok).reading
    }

    // 真实 UM34C 帧。简报粘贴的 F0 为 127 字节（中间零区漏 3 字节），
    // 此处按原样插入 3 个零字节补成 130 字节；其 byte97=0x01 使校验和为 0x8c（D+=0.01）。
    private val f0Raw = hex("0d4c01fe0000000000000014004400000000000b000000380000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001000000070000000000000000000a000000000000000200040001869f0000688c")
    private val f0: ByteArray = ByteArray(130).also {
        System.arraycopy(f0Raw, 0, it, 0, 24)
        System.arraycopy(f0Raw, 24, it, 27, f0Raw.size - 24)
    }
    private val f1 = hex("0d4c01fe0000000000000014004500000000000b000000380000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000070000000000000000000a000000000000000200040001869f0000688d")
    private val f2 = hex("0d4c01fe0000000000000015004600000000000b000000380000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000070000000000000000000a000000000000000200040001869f0000688d")
    private val f3 = hex("0d4c01fc0000000000000015004600000000000b000000380000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000070000000000000000000a000000000000000200040001869f0000688f")

    private fun assertRealReading(r: UmReading, tempC: Int, tempF: Int, dPlus: String, voltage: String = "5.10") {
        assertEquals("UM34C", r.model)
        assertEquals(0x0D4C, r.modelId)
        assertDec(voltage, r.voltage)
        assertDec("0.000", r.current)
        assertDec("0.000", r.power)
        assertEquals(0L, r.powerMw)
        assertEquals(tempC, r.temperatureC)
        assertEquals(tempF, r.temperatureF)
        assertEquals(0, r.selectedGroup)
        assertEquals(10, r.groups.size)
        assertEquals(UmGroup(11L, 56L), r.groups[0])
        for (i in 1..9) assertEquals(UmGroup(0L, 0L), r.groups[i])
        assertDec(dPlus, r.dataLinePlus)
        assertDec("0.00", r.dataLineMinus)
        assertEquals(7, r.chargingModeId)
        assertEquals("DCP1.5A", r.chargingMode)
        assertEquals(0L, r.recordMah)
        assertEquals(0L, r.recordMwh)
        assertDec("0.10", r.recordThreshold)
        assertEquals(0L, r.recordSeconds)
        assertFalse(r.recordingActive)
        assertEquals(2, r.screenTimeoutMin)
        assertEquals(4, r.brightness)
        assertDec("9999.9", r.resistance)
        assertEquals(0, r.screen)
        assertTrue(r.checksumVerified)
    }

    @Test
    fun rawF0FromBriefingIsShortByThreeBytes() {
        assertEquals(127, f0Raw.size)
        val res = UmMeterCodec.parse(f0Raw)
        assertTrue(res is UmMeterCodec.ParseResult.Invalid)
        assertEquals("bad_length", (res as UmMeterCodec.ParseResult.Invalid).reason)
    }

    @Test
    fun realFrameF0Fields() {
        assertEquals(130, f0.size)
        assertEquals(0x8c, UmMeterCodec.checksum(f0))
        val r = parseOk(f0)
        assertRealReading(r, 20, 68, "0.01")
    }

    @Test
    fun realFrameF1Fields() {
        val r = parseOk(f1)
        assertRealReading(r, 20, 69, "0.00")
    }

    @Test
    fun realFrameF2Fields() {
        val r = parseOk(f2)
        assertRealReading(r, 21, 70, "0.00")
    }

    @Test
    fun realFrameF3Fields() {
        // F3 电压原始字节为 01fc = 508 → 5.08 V（简报误写为 5.10，以帧字节为准）。
        val r = parseOk(f3)
        assertRealReading(r, 21, 70, "0.00", voltage = "5.08")
    }

    @Test
    fun checksumRealFrames() {
        assertEquals(0x8c, UmMeterCodec.checksum(f0))
        assertEquals(0x8d, UmMeterCodec.checksum(f1))
        assertEquals(0x8d, UmMeterCodec.checksum(f2))
        assertEquals(0x8f, UmMeterCodec.checksum(f3))
    }

    @Test
    fun checksumShortFrameReturnsNull() {
        assertNull(UmMeterCodec.checksum(ByteArray(0)))
        assertNull(UmMeterCodec.checksum(ByteArray(129)))
        assertNotNull(UmMeterCodec.checksum(ByteArray(130)))
    }

    @Test
    fun modelAtKnownAndUnknown() {
        assertEquals(0x0963, UmMeterCodec.modelAt(FrameBuilder(0x0963).build(), 0))
        assertEquals(0x09C9, UmMeterCodec.modelAt(FrameBuilder(0x09C9).build(), 0))
        assertEquals(0x0D4C, UmMeterCodec.modelAt(FrameBuilder(0x0D4C).build(), 0))
        assertNull(UmMeterCodec.modelAt(FrameBuilder(0x1234).build(), 0))
    }

    @Test
    fun modelAtBoundsDoNotThrow() {
        val buf = ByteArray(10)
        assertNull(UmMeterCodec.modelAt(buf, -1))
        assertNull(UmMeterCodec.modelAt(buf, 9))
        assertNull(UmMeterCodec.modelAt(buf, 10))
        assertNull(UmMeterCodec.modelAt(buf, Int.MAX_VALUE))
        assertNull(UmMeterCodec.modelAt(ByteArray(0), 0))
    }

    @Test
    fun syntheticUm24cScalesAndNoChecksum() {
        val frame = FrameBuilder(0x0963)
            .u16(2, 519)       // 5.19 V
            .u16(4, 1234)      // 1.234 A
            .u32(6, 4321L)     // 4.321 W
            .u16(96, 200)      // 2.00 V
            .u16(110, 15)      // 0.15 A
            .u32(122, 1500L)   // 150.0 Ω
            .build()
        frame[129] = 0xf1.toByte()
        val r = parseOk(frame)
        assertEquals("UM24C", r.model)
        assertEquals(0x0963, r.modelId)
        assertDec("5.19", r.voltage)
        assertDec("1.234", r.current)
        assertDec("4.321", r.power)
        assertEquals(4321L, r.powerMw)
        assertDec("2.00", r.dataLinePlus)
        assertDec("0.15", r.recordThreshold)
        assertDec("150.0", r.resistance)
        assertFalse(r.checksumVerified)
    }

    @Test
    fun syntheticUm25cHigherResolution() {
        val frame = FrameBuilder(0x09C9)
            .u16(2, 5190)
            .u16(4, 12345)
            .u32(6, 1234L)
            .build()
        frame[129] = 0xf1.toByte()
        val r = parseOk(frame)
        assertEquals("UM25C", r.model)
        assertEquals(0x09C9, r.modelId)
        assertDec("5.190", r.voltage)
        assertDec("1.2345", r.current)
        assertDec("1.234", r.power)
        assertFalse(r.checksumVerified)
    }

    @Test
    fun syntheticUm34cValidChecksum() {
        val frame = FrameBuilder(0x0D4C).u16(2, 500).u16(4, 100).build()
        val r = parseOk(frame)
        assertEquals("UM34C", r.model)
        assertDec("5.00", r.voltage)
        assertDec("0.100", r.current)
        assertTrue(r.checksumVerified)
    }

    @Test
    fun syntheticUm34cBadChecksumRejected() {
        val frame = FrameBuilder(0x0D4C).u16(2, 500).build()
        frame[23] = (frame[23].toInt() xor 0x01).toByte()
        val res = UmMeterCodec.parse(frame)
        assertTrue(res is UmMeterCodec.ParseResult.Invalid)
        val inv = res as UmMeterCodec.ParseResult.Invalid
        assertEquals("checksum_mismatch", inv.reason)
        assertEquals(0x0D4C, inv.modelId)
        assertNotNull(inv.expectedChecksum)
        assertNotNull(inv.actualChecksum)
        assertTrue(inv.expectedChecksum != inv.actualChecksum)
    }

    @Test
    fun unknownModelIdRejected() {
        val frame = ByteArray(130)
        setU16(frame, 0, 0x1234)
        val res = UmMeterCodec.parse(frame)
        assertTrue(res is UmMeterCodec.ParseResult.Invalid)
        val inv = res as UmMeterCodec.ParseResult.Invalid
        assertEquals("unknown_model", inv.reason)
        assertEquals(0x1234, inv.modelId)
    }

    @Test
    fun badLengthRejected() {
        val short = UmMeterCodec.parse(ByteArray(129))
        assertEquals("bad_length", (short as UmMeterCodec.ParseResult.Invalid).reason)
        val long = UmMeterCodec.parse(ByteArray(131))
        assertEquals("bad_length", (long as UmMeterCodec.ParseResult.Invalid).reason)
    }

    @Test
    fun chargingModeTableAndUnknown() {
        val expected = mapOf(
            0 to "UNKNOWN", 1 to "QC2.0", 2 to "QC3.0", 3 to "APP2.4A", 4 to "APP2.1A",
            5 to "APP1.0A", 6 to "APP0.5A", 7 to "DCP1.5A", 8 to "SAMSUNG",
        )
        for ((id, name) in expected) {
            val r = parseOk(FrameBuilder(0x0963).u16(100, id).build())
            assertEquals(id, r.chargingModeId)
            assertEquals(name, r.chargingMode)
        }
        val r99 = parseOk(FrameBuilder(0x0963).u16(100, 99).build())
        assertEquals(99, r99.chargingModeId)
        assertNull(r99.chargingMode)
    }

    @Test
    fun selectedGroupAndAllTenGroups() {
        val frame = FrameBuilder(0x0963)
            .u16(14, 3)
            .u32(16, 100L).u32(20, 200L)
            .u32(16 + 5 * 8, 1234L).u32(20 + 5 * 8, 5678L)
            .u32(16 + 9 * 8, 9L).u32(20 + 9 * 8, 10L)
            .build()
        val r = parseOk(frame)
        assertEquals(3, r.selectedGroup)
        assertEquals(10, r.groups.size)
        assertEquals(UmGroup(100L, 200L), r.groups[0])
        assertEquals(UmGroup(1234L, 5678L), r.groups[5])
        assertEquals(UmGroup(9L, 10L), r.groups[9])
        assertEquals(UmGroup(0L, 0L), r.groups[1])
    }

    @Test
    fun recordFieldsParsed() {
        val frame = FrameBuilder(0x0963)
            .u32(102, 123456L)
            .u32(106, 654321L)
            .u16(110, 250)
            .u32(112, 3600L)
            .u16(116, 1)
            .build()
        val r = parseOk(frame)
        assertEquals(123456L, r.recordMah)
        assertEquals(654321L, r.recordMwh)
        assertDec("2.50", r.recordThreshold)
        assertEquals(3600L, r.recordSeconds)
        assertTrue(r.recordingActive)
    }

    @Test
    fun recordingActiveZeroIsFalse() {
        val r = parseOk(FrameBuilder(0x0963).u16(116, 0).build())
        assertFalse(r.recordingActive)
    }

    @Test
    fun screenSettingsParsed() {
        val r = parseOk(FrameBuilder(0x0963).u16(118, 9).u16(120, 5).u16(126, 2).build())
        assertEquals(9, r.screenTimeoutMin)
        assertEquals(5, r.brightness)
        assertEquals(2, r.screen)
    }

    @Test
    fun temperatureAndDataLineValues() {
        val r = parseOk(
            FrameBuilder(0x0963)
                .u16(10, 42).u16(12, 108)
                .u16(96, 512).u16(98, 1024)
                .build()
        )
        assertEquals(42, r.temperatureC)
        assertEquals(108, r.temperatureF)
        assertDec("5.12", r.dataLinePlus)
        assertDec("10.24", r.dataLineMinus)
    }

    @Test
    fun readingJsonRealF0() {
        val json = UmMeterCodec.readingJson(parseOk(f0)).toString()
        assertTrue(json.contains("\"voltage\":5.10"))
        assertTrue(json.contains("\"current\":0.000"))
        assertTrue(json.contains("\"power\":0.000"))
        assertTrue(json.contains("\"resistance\":9999.9"))
        assertTrue(json.contains("\"threshold\":0.10"))
        assertTrue(json.contains("\"modelId\":\"0x0d4c\""))
        assertTrue(json.contains("\"checksumVerified\":true"))

        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals("UM34C", root["model"]!!.jsonPrimitive.content)
        assertEquals("DCP1.5A", root["chargingMode"]!!.jsonPrimitive.content)
        assertEquals(7, root["chargingModeId"]!!.jsonPrimitive.int)
        assertEquals(10, root["groups"]!!.jsonArray.size)
        assertEquals(11, root["groups"]!!.jsonArray[0].jsonObject["mah"]!!.jsonPrimitive.int)
        assertEquals(56, root["groups"]!!.jsonArray[0].jsonObject["mwh"]!!.jsonPrimitive.int)
        assertEquals(false, root["record"]!!.jsonObject["active"]!!.jsonPrimitive.boolean)
        assertEquals(2, root["settings"]!!.jsonObject["screenTimeoutMin"]!!.jsonPrimitive.int)
        assertEquals(4, root["settings"]!!.jsonObject["brightness"]!!.jsonPrimitive.int)
        assertEquals(0, root["settings"]!!.jsonObject["screen"]!!.jsonPrimitive.int)
    }

    @Test
    fun readingJsonChargingModeNull() {
        val r = parseOk(FrameBuilder(0x0963).u16(100, 99).build())
        val root = UmMeterCodec.readingJson(r)
        assertTrue(root["chargingMode"] is JsonNull)
        assertEquals(99, root["chargingModeId"]!!.jsonPrimitive.int)
    }

    @Test
    fun readingJsonModelIdLowercaseHex() {
        val um24 = UmMeterCodec.readingJson(parseOk(FrameBuilder(0x0963).build()))
        assertEquals("0x0963", um24["modelId"]!!.jsonPrimitive.content)
        val um25 = UmMeterCodec.readingJson(parseOk(FrameBuilder(0x09C9).build()))
        assertEquals("0x09c9", um25["modelId"]!!.jsonPrimitive.content)
    }

    @Test
    fun limitsExactlySevenWithKeyPhrases() {
        assertEquals(7, UmMeterText.LIMITS.size)
        val joined = UmMeterText.LIMITS.joinToString("\n")
        for (phrase in listOf(
            "0x0963", "0x0d4c", "经典蓝牙 SPP", "0xF0", "checksumErrors", "BLUETOOTH_CONNECT",
        )) {
            assertTrue("missing $phrase", joined.contains(phrase))
        }
    }

    @Test
    fun guideTextsNonBlank() {
        assertTrue(UmMeterText.GUIDE_NO_DATA.isNotBlank())
        assertTrue(UmMeterText.GUIDE_NO_DEVICE.isNotBlank())
        assertTrue(UmMeterText.GUIDE_NOT_BONDED.isNotBlank())
        assertTrue(UmMeterText.GUIDE_MULTIPLE.isNotBlank())
    }

    // ---------- UmFramer ----------

    @Test
    fun framerWholeFrame() {
        val framer = UmFramer()
        val results = framer.feed(f1)
        assertEquals(1, results.size)
        assertTrue(results[0] is UmMeterCodec.ParseResult.Ok)
        assertEquals(0, framer.pendingBytes())
    }

    @Test
    fun framerByteByByte() {
        val framer = UmFramer()
        val results = mutableListOf<UmMeterCodec.ParseResult>()
        for (b in f1) results.addAll(framer.feed(byteArrayOf(b)))
        assertEquals(1, results.size)
        assertTrue(results[0] is UmMeterCodec.ParseResult.Ok)
        assertEquals(0, framer.pendingBytes())
    }

    @Test
    fun framerLeadingNoise() {
        val framer = UmFramer()
        val noise = hex("ff001337")
        val results = framer.feed(noise + f1)
        assertEquals(1, results.size)
        assertTrue(results[0] is UmMeterCodec.ParseResult.Ok)
        assertTrue(framer.droppedNoiseBytes() > 0)
    }

    @Test
    fun framerTwoFramesConcatenated() {
        val framer = UmFramer()
        val results = framer.feed(f1 + f2)
        assertEquals(2, results.size)
        assertTrue(results.all { it is UmMeterCodec.ParseResult.Ok })
        assertEquals(0, framer.pendingBytes())
    }

    @Test
    fun framerUnknownModelNoiseThenRealFrame() {
        val framer = UmFramer()
        val noise = ByteArray(130)
        setU16(noise, 0, 0x1234)
        val results = framer.feed(noise + f1)
        assertEquals(1, results.size)
        assertTrue(results[0] is UmMeterCodec.ParseResult.Ok)
        assertTrue(framer.droppedNoiseBytes() > 0)
    }

    @Test
    fun framerBadChecksumThenGoodFrame() {
        val framer = UmFramer()
        val bad = f1.copyOf()
        bad[129] = (bad[129].toInt() xor 0x01).toByte()
        val results = framer.feed(bad + f1)
        assertEquals(2, results.size)
        assertTrue(results[0] is UmMeterCodec.ParseResult.Invalid)
        assertEquals(
            "checksum_mismatch",
            (results[0] as UmMeterCodec.ParseResult.Invalid).reason,
        )
        assertTrue(results[1] is UmMeterCodec.ParseResult.Ok)
    }

    @Test
    fun framerModelIdAcrossChunkBoundary() {
        val framer = UmFramer()
        val first = framer.feed(byteArrayOf(f1[0]))
        assertTrue(first.isEmpty())
        assertEquals(1, framer.pendingBytes())
        val second = framer.feed(f1.copyOfRange(1, f1.size))
        assertEquals(1, second.size)
        assertTrue(second[0] is UmMeterCodec.ParseResult.Ok)
    }

    @Test
    fun framerNoiseFloodBounded() {
        val framer = UmFramer()
        val flood = ByteArray(2000) { 0xff.toByte() }
        val results = framer.feed(flood)
        assertTrue(results.isEmpty())
        assertTrue(framer.pendingBytes() <= 520)
        assertTrue(framer.droppedNoiseBytes() > 0)
    }

    @Test
    fun framerPartialFramePendingAndReset() {
        val framer = UmFramer()
        assertTrue(framer.feed(f1.copyOfRange(0, 50)).isEmpty())
        assertEquals(50, framer.pendingBytes())
        val results = framer.feed(f1.copyOfRange(50, f1.size))
        assertEquals(1, results.size)
        assertEquals(0, framer.pendingBytes())
        framer.feed(hex("ff"))
        framer.reset()
        assertEquals(0, framer.pendingBytes())
        assertEquals(0L, framer.droppedNoiseBytes())
    }

    @Test
    fun framerFirstFramePlusPartialSecond() {
        val framer = UmFramer()
        val results = framer.feed(f1 + f2.copyOfRange(0, 60))
        assertEquals(1, results.size)
        assertEquals(60, framer.pendingBytes())
    }

    @Test
    fun framerNoiseFloodThenModelIdSplitAcrossChunks() {
        val framer = UmFramer()
        assertTrue(framer.feed(ByteArray(700) { 0xff.toByte() }).isEmpty())
        assertEquals(1, framer.pendingBytes())
        assertEquals(699L, framer.droppedNoiseBytes())
        assertTrue(framer.feed(byteArrayOf(f1[0])).isEmpty())
        val results = framer.feed(f1.copyOfRange(1, f1.size))
        assertEquals(1, results.size)
        assertTrue(results[0] is UmMeterCodec.ParseResult.Ok)
        assertEquals(0, framer.pendingBytes())
        assertEquals(700L, framer.droppedNoiseBytes())
    }

    // ---------- UmMeterStats ----------

    private fun readingWith(powerMw: Long, tempC: Int = 20, voltageRaw: Int = 500): UmReading =
        parseOk(
            FrameBuilder(0x0963)
                .u16(2, voltageRaw)
                .u16(4, 1000)
                .u32(6, powerMw)
                .u16(10, tempC)
                .build()
        )

    @Test
    fun statsEmptyReturnsNull() {
        assertNull(UmMeterStats.compute(emptyList()))
    }

    @Test
    fun statsSingleSample() {
        val r = readingWith(1000L, tempC = 25)
        val s = UmMeterStats.compute(listOf(100L to r))!!
        assertEquals(0L, s.sampleSpanMs)
        assertNull(s.sampledEnergyMwh)
        assertDec("1.000", s.power.avg)
        assertDec("1.000", s.power.latest)
        assertDec("1.000", s.power.min)
        assertDec("1.000", s.power.max)
        assertDec("5.00", s.voltage.latest)
        assertEquals("25", s.temperatureC.latest.toPlainString())
        assertEquals("25.000", s.temperatureC.avg.toPlainString())
    }

    @Test
    fun statsTwoSamplesEnergyTrapezoid() {
        val r1 = readingWith(1000L, tempC = 20)
        val r2 = readingWith(3000L, tempC = 25)
        val s = UmMeterStats.compute(listOf(0L to r1, 1000L to r2))!!
        assertEquals(1000L, s.sampleSpanMs)
        assertDec("2.000", s.power.avg)
        assertDec("1.000", s.power.min)
        assertDec("3.000", s.power.max)
        assertDec("3.000", s.power.latest)
        assertEquals("0.5556", s.sampledEnergyMwh!!.toPlainString())
        assertDec("20", s.temperatureC.min)
        assertDec("25", s.temperatureC.max)
        assertDec("25", s.temperatureC.latest)
        assertEquals("22.500", s.temperatureC.avg.toPlainString())
    }

    @Test
    fun statsZeroSpanEnergyNull() {
        val r = readingWith(1000L)
        val s = UmMeterStats.compute(listOf(500L to r, 500L to r))!!
        assertEquals(0L, s.sampleSpanMs)
        assertNull(s.sampledEnergyMwh)
        assertDec("1.000", s.power.avg)
    }

    @Test
    fun statsJsonShape() {
        val r1 = readingWith(1000L, tempC = 20)
        val r2 = readingWith(3000L, tempC = 25)
        val s = UmMeterStats.compute(listOf(0L to r1, 1000L to r2))!!
        val json = UmMeterStats.statsJson(s).toString()
        val root = Json.parseToJsonElement(json).jsonObject
        for (key in listOf("voltage", "current", "power", "temperatureC", "sampleSpanMs", "sampledEnergyMwh")) {
            assertTrue("missing $key", root.containsKey(key))
        }
        val power = root["power"]!!.jsonObject
        for (key in listOf("min", "max", "avg", "latest")) {
            assertTrue("missing power.$key", power.containsKey(key))
        }
        assertEquals(1000L, root["sampleSpanMs"]!!.jsonPrimitive.content.toLong())
        assertEquals("0.5556", root["sampledEnergyMwh"]!!.jsonPrimitive.content)
        assertEquals("2.000", power["avg"]!!.jsonPrimitive.content)
        val single = UmMeterStats.compute(listOf(0L to r1))!!
        val singleRoot = Json.parseToJsonElement(UmMeterStats.statsJson(single).toString()).jsonObject
        assertTrue(singleRoot["sampledEnergyMwh"] is JsonNull)
    }
}
