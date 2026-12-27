package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * R157：BleHealthCodec 纯 JVM 单测。
 * 测试向量按 Bluetooth SIG GATT 健康档案字段逐字节手工构造，不依赖真机。
 */
class BleHealthCodecTest {

    private fun ints(vararg v: Int): IntArray = v
    private fun u16(v: Int): IntArray = intArrayOf(v and 0xFF, (v shr 8) and 0xFF)

    private fun bytesOf(vararg chunks: IntArray): ByteArray {
        val out = ArrayList<Byte>()
        for (chunk in chunks) for (v in chunk) out.add(v.toByte())
        return out.toByteArray()
    }

    private fun ts(year: Int = 2026, month: Int = 11, day: Int = 12, hour: Int = 8, minute: Int = 30, second: Int = 45): IntArray =
        intArrayOf(year and 0xFF, (year shr 8) and 0xFF, month, day, hour, minute, second)

    private fun parseWeight(bytes: ByteArray): JsonObject? = BleHealthCodec.parse("weight", bytes)
    private fun parseBp(bytes: ByteArray): JsonObject? = BleHealthCodec.parse("blood_pressure", bytes)
    private fun parseBody(bytes: ByteArray): JsonObject? = BleHealthCodec.parse("body_composition", bytes)

    private fun JsonObject.dbl(key: String): Double = getValue(key).jsonPrimitive.double
    private fun JsonObject.intv(key: String): Int = getValue(key).jsonPrimitive.int
    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.bool(key: String): Boolean = getValue(key).jsonPrimitive.boolean

    private fun assertClose(expected: Double, actual: Double) {
        assertEquals(expected, actual, 1e-9)
    }

    /* ------------------------------ weight ------------------------------ */

    @Test
    fun weightSiBasic() {
        val json = parseWeight(bytesOf(ints(0x00), u16(14000)))!!
        assertEquals("weight", json.str("type"))
        assertEquals("kg", json.str("unit"))
        assertClose(70.0, json.dbl("weight"))
        assertClose(70.0, json.dbl("weightKg"))
        assertFalse(json.containsKey("timestamp"))
        assertFalse(json.containsKey("userId"))
        assertFalse(json.containsKey("bmi"))
        assertFalse(json.containsKey("heightM"))
    }

    @Test
    fun weightImperialBasic() {
        val json = parseWeight(bytesOf(ints(0x01), u16(1540)))!!
        assertEquals("lb", json.str("unit"))
        assertClose(15.4, json.dbl("weight"))
        assertClose(6.985, json.dbl("weightKg"))
    }

    @Test
    fun weightAllOptionalFields() {
        val bytes = bytesOf(
            ints(0x0E),
            u16(14000),
            ts(),
            ints(7),
            u16(235),
            u16(1750),
        )
        val json = parseWeight(bytes)!!
        assertClose(70.0, json.dbl("weightKg"))
        assertEquals("2026-11-12T08:30:45", json.str("timestamp"))
        assertEquals(7, json.intv("userId"))
        assertClose(23.5, json.dbl("bmi"))
        assertClose(1.75, json.dbl("heightM"))
    }

    @Test
    fun weightTimestampOnly() {
        val json = parseWeight(bytesOf(ints(0x02), u16(14000), ts()))!!
        assertEquals("2026-11-12T08:30:45", json.str("timestamp"))
        assertFalse(json.containsKey("userId"))
        assertFalse(json.containsKey("bmi"))
        assertFalse(json.containsKey("heightM"))
    }

    @Test
    fun weightUserIdOnly() {
        val json = parseWeight(bytesOf(ints(0x04), u16(14000), ints(3)))!!
        assertEquals(3, json.intv("userId"))
        assertFalse(json.containsKey("timestamp"))
    }

    @Test
    fun weightBmiAndHeightOnly() {
        val json = parseWeight(bytesOf(ints(0x08), u16(14000), u16(220), u16(1680)))!!
        assertClose(22.0, json.dbl("bmi"))
        assertClose(1.68, json.dbl("heightM"))
        assertFalse(json.containsKey("timestamp"))
        assertFalse(json.containsKey("userId"))
    }

    @Test
    fun weightImperialBmiAndHeightConversion() {
        val json = parseWeight(bytesOf(ints(0x09), u16(1540), u16(235), u16(690)))!!
        assertEquals("lb", json.str("unit"))
        assertClose(15.4, json.dbl("weight"))
        assertClose(23.5, json.dbl("bmi"))
        assertClose(1.753, json.dbl("heightM"))
    }

    @Test
    fun weightSentinelWeightReturnsNull() {
        assertNull(parseWeight(bytesOf(ints(0x00), u16(0xFFFF))))
    }

    @Test
    fun weightSentinelBmiOmitsBmiOnly() {
        val json = parseWeight(bytesOf(ints(0x08), u16(14000), u16(0xFFFF), u16(1750)))!!
        assertFalse(json.containsKey("bmi"))
        assertClose(1.75, json.dbl("heightM"))
        assertClose(70.0, json.dbl("weightKg"))
    }

    @Test
    fun weightSentinelHeightOmitsHeightOnly() {
        val json = parseWeight(bytesOf(ints(0x08), u16(14000), u16(235), u16(0xFFFF)))!!
        assertClose(23.5, json.dbl("bmi"))
        assertFalse(json.containsKey("heightM"))
    }

    @Test
    fun weightInvalidTimestampIsOmitted() {
        val json = parseWeight(bytesOf(ints(0x02), u16(14000), ts(month = 13)))!!
        assertFalse(json.containsKey("timestamp"))
        assertClose(70.0, json.dbl("weightKg"))
    }

    @Test
    fun weightReservedFlagBitsIgnored() {
        val json = parseWeight(bytesOf(ints(0xF0), u16(1000)))!!
        assertEquals("kg", json.str("unit"))
        assertClose(5.0, json.dbl("weightKg"))
    }

    @Test
    fun weightTruncatedAnyPositionReturnsNull() {
        val full = bytesOf(ints(0x0E), u16(14000), ts(), ints(7), u16(235), u16(1750))
        for (n in 0 until full.size) {
            assertNull("len=$n", parseWeight(full.copyOf(n)))
        }
    }

    /* -------------------------- blood pressure -------------------------- */

    @Test
    fun bloodPressureMmHgBasic() {
        val json = parseBp(bytesOf(ints(0x00), u16(120), u16(80), u16(93)))!!
        assertEquals("blood_pressure", json.str("type"))
        assertEquals("mmHg", json.str("unit"))
        assertClose(120.0, json.dbl("systolic"))
        assertClose(80.0, json.dbl("diastolic"))
        assertClose(93.0, json.dbl("map"))
        assertClose(120.0, json.dbl("systolicMmHg"))
        assertClose(80.0, json.dbl("diastolicMmHg"))
        assertClose(93.0, json.dbl("mapMmHg"))
        assertFalse(json.containsKey("pulseRate"))
        assertFalse(json.containsKey("userId"))
        assertFalse(json.containsKey("timestamp"))
        assertFalse(json.containsKey("status"))
    }

    @Test
    fun bloodPressureKpaConversion() {
        // IEEE-11073 SFLOAT: 16.0=0xF0A0, 10.7=0xF06B, 12.3=0xF07B
        val json = parseBp(bytesOf(ints(0x01), u16(0xF0A0), u16(0xF06B), u16(0xF07B)))!!
        assertEquals("kPa", json.str("unit"))
        assertClose(16.0, json.dbl("systolic"))
        assertClose(10.7, json.dbl("diastolic"))
        assertClose(12.3, json.dbl("map"))
        assertClose(120.0, json.dbl("systolicMmHg"))
        assertClose(80.3, json.dbl("diastolicMmHg"))
        assertClose(92.3, json.dbl("mapMmHg"))
    }

    @Test
    fun bloodPressureAllOptionalFields() {
        val bytes = bytesOf(
            ints(0x1E),
            u16(120),
            u16(80),
            u16(93),
            ts(),
            u16(0x0048),
            ints(5),
            u16(0x0005),
        )
        val json = parseBp(bytes)!!
        assertEquals("2026-11-12T08:30:45", json.str("timestamp"))
        assertClose(72.0, json.dbl("pulseRate"))
        assertEquals(5, json.intv("userId"))
        val status = json.getValue("status").jsonObject
        assertTrue(status.bool("bodyMovement"))
        assertFalse(status.bool("cuffTooLoose"))
        assertTrue(status.bool("irregularPulse"))
        assertEquals("within", status.str("pulseRateRange"))
        assertFalse(status.bool("improperMeasurementPosition"))
    }

    @Test
    fun bloodPressureStatusPulseRateRangeBits() {
        val above = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0x0008)))!!
        assertEquals("aboveUpper", above.getValue("status").jsonObject.str("pulseRateRange"))
        assertFalse(above.getValue("status").jsonObject.bool("improperMeasurementPosition"))

        val below = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0x0010)))!!
        assertEquals("belowLower", below.getValue("status").jsonObject.str("pulseRateRange"))
        assertFalse(below.getValue("status").jsonObject.bool("improperMeasurementPosition"))

        val reserved = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0x0018)))!!
        assertEquals("reserved", reserved.getValue("status").jsonObject.str("pulseRateRange"))
        assertFalse(reserved.getValue("status").jsonObject.bool("improperMeasurementPosition"))

        val within = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0x0000)))!!
        assertEquals("within", within.getValue("status").jsonObject.str("pulseRateRange"))
        assertFalse(within.getValue("status").jsonObject.bool("improperMeasurementPosition"))
    }

    @Test
    fun bloodPressureImproperPositionBit() {
        val json = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0x0020)))!!
        val status = json.getValue("status").jsonObject
        assertEquals("within", status.str("pulseRateRange"))
        assertTrue(status.bool("improperMeasurementPosition"))
    }

    @Test
    fun bloodPressureStatusAllBits() {
        val json = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0xFFFF)))!!
        val status = json.getValue("status").jsonObject
        assertTrue(status.bool("bodyMovement"))
        assertTrue(status.bool("cuffTooLoose"))
        assertTrue(status.bool("irregularPulse"))
        assertEquals("reserved", status.str("pulseRateRange"))
        assertTrue(status.bool("improperMeasurementPosition"))
    }

    @Test
    fun bloodPressurePulseRateDecimal() {
        // 72.5 = mantissa 725 (0x2D5), exponent -1 -> 0xF2D5
        val json = parseBp(bytesOf(ints(0x04), u16(120), u16(80), u16(93), u16(0xF2D5)))!!
        assertClose(72.5, json.dbl("pulseRate"))
    }

    @Test
    fun bloodPressureSfloatNegativeMantissaPositiveExponent() {
        // mantissa -1 (0xFFF), exponent +1 -> -10.0 => raw 0x1FFF
        val json = parseBp(bytesOf(ints(0x04), u16(120), u16(80), u16(93), u16(0x1FFF)))!!
        assertClose(-10.0, json.dbl("pulseRate"))
    }

    @Test
    fun bloodPressureSfloatPrecisionAndNegativeExponents() {
        // kPa: sys 0xE641 = 1601×10^-2 = 16.01, dia 0xD001 = 1×10^-3 = 0.001,
        // map 0xE645 = 1605×10^-2 = 16.05, pulse 0xE2D5 = 725×10^-2 = 7.25
        val json = parseBp(bytesOf(ints(0x05), u16(0xE641), u16(0xD001), u16(0xE645), u16(0xE2D5)))!!
        assertEquals("kPa", json.str("unit"))
        assertClose(16.01, json.dbl("systolic"))
        assertClose(0.001, json.dbl("diastolic"))
        assertClose(16.05, json.dbl("map"))
        assertClose(7.25, json.dbl("pulseRate"))
        // systolicMmHg 仍保留 1 位小数：16.01 × 7.50062 = 120.0849262 -> 120.1
        val systolicMmHg = json.dbl("systolicMmHg")
        assertClose(120.1, systolicMmHg)
        assertClose(Math.round(systolicMmHg * 10) / 10.0, systolicMmHg)

        // JSON 字符串往返后仍为数值类型且数值不变
        val reparsed = Json.parseToJsonElement(json.toString()).jsonObject
        for (key in listOf("systolic", "diastolic", "map", "pulseRate", "systolicMmHg")) {
            val primitive = reparsed.getValue(key) as JsonPrimitive
            assertFalse("$key should be numeric", primitive.isString)
            assertClose(json.dbl(key), primitive.double)
        }
    }

    @Test
    fun bloodPressureSfloatSpecialValues() {
        // All special SFLOAT values as systolic -> whole parse fails
        for (raw in listOf(0x07FE, 0x07FF, 0x0800, 0x0801, 0x0802)) {
            assertNull("sys=0x${raw.toString(16)}", parseBp(bytesOf(ints(0x00), u16(raw), u16(80), u16(93))))
            // as pulseRate -> field omitted
            val json = parseBp(bytesOf(ints(0x04), u16(120), u16(80), u16(93), u16(raw)))!!
            assertFalse("pulse=0x${raw.toString(16)}", json.containsKey("pulseRate"))
        }
    }

    @Test
    fun bloodPressureTimestampOnly() {
        val json = parseBp(bytesOf(ints(0x02), u16(120), u16(80), u16(93), ts()))!!
        assertEquals("2026-11-12T08:30:45", json.str("timestamp"))
        assertFalse(json.containsKey("pulseRate"))
        assertFalse(json.containsKey("userId"))
        assertFalse(json.containsKey("status"))
    }

    @Test
    fun bloodPressurePulseRateOnly() {
        val json = parseBp(bytesOf(ints(0x04), u16(120), u16(80), u16(93), u16(0x0042)))!!
        assertClose(66.0, json.dbl("pulseRate"))
        assertFalse(json.containsKey("timestamp"))
    }

    @Test
    fun bloodPressureUserIdOnly() {
        val json = parseBp(bytesOf(ints(0x08), u16(120), u16(80), u16(93), ints(9)))!!
        assertEquals(9, json.intv("userId"))
        assertFalse(json.containsKey("pulseRate"))
    }

    @Test
    fun bloodPressureStatusOnly() {
        val json = parseBp(bytesOf(ints(0x10), u16(120), u16(80), u16(93), u16(0x0008)))!!
        val status = json.getValue("status").jsonObject
        assertFalse(status.bool("bodyMovement"))
        assertFalse(status.bool("cuffTooLoose"))
        assertFalse(status.bool("irregularPulse"))
        assertEquals("aboveUpper", status.str("pulseRateRange"))
        assertFalse(status.bool("improperMeasurementPosition"))
    }

    @Test
    fun bloodPressureInvalidTimestampIsOmitted() {
        val json = parseBp(bytesOf(ints(0x02), u16(120), u16(80), u16(93), ts(year = 1581)))!!
        assertFalse(json.containsKey("timestamp"))
        assertClose(120.0, json.dbl("systolicMmHg"))
    }

    @Test
    fun bloodPressureReservedFlagBitsIgnored() {
        val json = parseBp(bytesOf(ints(0xE0), u16(120), u16(80), u16(93)))!!
        assertEquals("mmHg", json.str("unit"))
        assertClose(120.0, json.dbl("systolic"))
    }

    @Test
    fun bloodPressureTruncatedAnyPositionReturnsNull() {
        val full = bytesOf(ints(0x1E), u16(120), u16(80), u16(93), ts(), u16(72), ints(5), u16(0x0005))
        for (n in 0 until full.size) {
            assertNull("len=$n", parseBp(full.copyOf(n)))
        }
    }

    /* -------------------------- body composition ------------------------ */

    @Test
    fun bodyCompositionSiMinimal() {
        val json = parseBody(bytesOf(u16(0x0000), u16(235)))!!
        assertEquals("body_composition", json.str("type"))
        assertEquals("si", json.str("sourceUnit"))
        assertClose(23.5, json.dbl("bodyFatPercent"))
        assertFalse(json.containsKey("timestamp"))
        assertFalse(json.containsKey("userId"))
        assertFalse(json.containsKey("basalMetabolismKj"))
        assertFalse(json.containsKey("multiPacket"))
    }

    @Test
    fun bodyCompositionImperialMinimal() {
        val json = parseBody(bytesOf(u16(0x0001), u16(250)))!!
        assertEquals("imperial", json.str("sourceUnit"))
        assertClose(25.0, json.dbl("bodyFatPercent"))
    }

    @Test
    fun bodyCompositionSiAllFields() {
        val bytes = bytesOf(
            u16(0x1FFE),
            u16(235),
            ts(),
            ints(9),
            u16(1500),
            u16(405),
            u16(50000),
            u16(60000),
            u16(55000),
            u16(40000),
            u16(5000),
            u16(14000),
            u16(1750),
        )
        val json = parseBody(bytes)!!
        assertEquals("si", json.str("sourceUnit"))
        assertClose(23.5, json.dbl("bodyFatPercent"))
        assertEquals("2026-11-12T08:30:45", json.str("timestamp"))
        assertEquals(9, json.intv("userId"))
        assertEquals(1500, json.intv("basalMetabolismKj"))
        assertClose(40.5, json.dbl("musclePercent"))
        assertClose(250.0, json.dbl("muscleMassKg"))
        assertClose(300.0, json.dbl("fatFreeMassKg"))
        assertClose(275.0, json.dbl("softLeanMassKg"))
        assertClose(200.0, json.dbl("bodyWaterMassKg"))
        assertClose(500.0, json.dbl("impedanceOhm"))
        assertClose(70.0, json.dbl("weightKg"))
        assertClose(1.75, json.dbl("heightM"))
        assertTrue(json.bool("multiPacket"))
    }

    @Test
    fun bodyCompositionImperialMassAndHeightConversion() {
        val bytes = bytesOf(
            u16(0x1FFF),
            u16(235),
            ts(),
            ints(1),
            u16(1500),
            u16(405),
            u16(1000),
            u16(2000),
            u16(1500),
            u16(3000),
            u16(5000),
            u16(1540),
            u16(690),
        )
        val json = parseBody(bytes)!!
        assertEquals("imperial", json.str("sourceUnit"))
        assertClose(23.5, json.dbl("bodyFatPercent"))
        assertClose(40.5, json.dbl("musclePercent"))
        assertClose(4.536, json.dbl("muscleMassKg"))
        assertClose(9.072, json.dbl("fatFreeMassKg"))
        assertClose(6.804, json.dbl("softLeanMassKg"))
        assertClose(13.608, json.dbl("bodyWaterMassKg"))
        assertClose(500.0, json.dbl("impedanceOhm"))
        assertClose(6.985, json.dbl("weightKg"))
        assertClose(1.753, json.dbl("heightM"))
        assertTrue(json.bool("multiPacket"))
    }

    @Test
    fun bodyCompositionEachOptionalFlagAlone() {
        // bit1 timestamp
        val withTs = parseBody(bytesOf(u16(0x0002), u16(235), ts()))!!
        assertEquals("2026-11-12T08:30:45", withTs.str("timestamp"))
        assertFalse(withTs.containsKey("userId"))

        // bit2 userId
        val withUser = parseBody(bytesOf(u16(0x0004), u16(235), ints(4)))!!
        assertEquals(4, withUser.intv("userId"))
        assertFalse(withUser.containsKey("timestamp"))

        // bit3 basalMetabolism
        val withBasal = parseBody(bytesOf(u16(0x0008), u16(235), u16(1450)))!!
        assertEquals(1450, withBasal.intv("basalMetabolismKj"))
        assertFalse(withBasal.containsKey("musclePercent"))

        // bit4 musclePercent
        val withMusclePct = parseBody(bytesOf(u16(0x0010), u16(235), u16(390)))!!
        assertClose(39.0, withMusclePct.dbl("musclePercent"))

        // bit5 muscleMass
        val withMuscleMass = parseBody(bytesOf(u16(0x0020), u16(235), u16(2000)))!!
        assertClose(10.0, withMuscleMass.dbl("muscleMassKg"))
        assertFalse(withMuscleMass.containsKey("fatFreeMassKg"))

        // bit6 fatFreeMass
        val withFatFree = parseBody(bytesOf(u16(0x0040), u16(235), u16(3000)))!!
        assertClose(15.0, withFatFree.dbl("fatFreeMassKg"))

        // bit7 softLeanMass
        val withSoftLean = parseBody(bytesOf(u16(0x0080), u16(235), u16(4000)))!!
        assertClose(20.0, withSoftLean.dbl("softLeanMassKg"))

        // bit8 bodyWaterMass
        val withWater = parseBody(bytesOf(u16(0x0100), u16(235), u16(5000)))!!
        assertClose(25.0, withWater.dbl("bodyWaterMassKg"))

        // bit9 impedance
        val withImpedance = parseBody(bytesOf(u16(0x0200), u16(235), u16(5200)))!!
        assertClose(520.0, withImpedance.dbl("impedanceOhm"))

        // bit10 weight
        val withWeight = parseBody(bytesOf(u16(0x0400), u16(235), u16(12000)))!!
        assertClose(60.0, withWeight.dbl("weightKg"))

        // bit11 height
        val withHeight = parseBody(bytesOf(u16(0x0800), u16(235), u16(1700)))!!
        assertClose(1.7, withHeight.dbl("heightM"))

        // bit12 multiPacket
        val withMulti = parseBody(bytesOf(u16(0x1000), u16(235)))!!
        assertTrue(withMulti.bool("multiPacket"))
        assertFalse(withMulti.containsKey("weightKg"))
    }

    @Test
    fun bodyCompositionSentinelBodyFatReturnsNull() {
        assertNull(parseBody(bytesOf(u16(0x0000), u16(0xFFFF))))
    }

    @Test
    fun bodyCompositionSentinelOptionalFieldsOmitted() {
        val basal = parseBody(bytesOf(u16(0x0008), u16(235), u16(0xFFFF)))!!
        assertFalse(basal.containsKey("basalMetabolismKj"))

        val impedance = parseBody(bytesOf(u16(0x0200), u16(235), u16(0xFFFF)))!!
        assertFalse(impedance.containsKey("impedanceOhm"))

        val weight = parseBody(bytesOf(u16(0x0400), u16(235), u16(0xFFFF)))!!
        assertFalse(weight.containsKey("weightKg"))

        val height = parseBody(bytesOf(u16(0x0800), u16(235), u16(0xFFFF)))!!
        assertFalse(height.containsKey("heightM"))

        val musclePercent = parseBody(bytesOf(u16(0x0010), u16(235), u16(0xFFFF)))!!
        assertFalse(musclePercent.containsKey("musclePercent"))

        val muscleMass = parseBody(bytesOf(u16(0x0020), u16(235), u16(0xFFFF)))!!
        assertFalse(muscleMass.containsKey("muscleMassKg"))

        val fatFreeMass = parseBody(bytesOf(u16(0x0040), u16(235), u16(0xFFFF)))!!
        assertFalse(fatFreeMass.containsKey("fatFreeMassKg"))

        val softLeanMass = parseBody(bytesOf(u16(0x0080), u16(235), u16(0xFFFF)))!!
        assertFalse(softLeanMass.containsKey("softLeanMassKg"))

        val bodyWaterMass = parseBody(bytesOf(u16(0x0100), u16(235), u16(0xFFFF)))!!
        assertFalse(bodyWaterMass.containsKey("bodyWaterMassKg"))
    }

    @Test
    fun bodyCompositionInvalidTimestampIsOmitted() {
        val json = parseBody(bytesOf(u16(0x0002), u16(235), ts(day = 32)))!!
        assertFalse(json.containsKey("timestamp"))
        assertClose(23.5, json.dbl("bodyFatPercent"))
    }

    @Test
    fun bodyCompositionReservedFlagBitsIgnored() {
        val json = parseBody(bytesOf(u16(0xE000), u16(235)))!!
        assertEquals("si", json.str("sourceUnit"))
        assertClose(23.5, json.dbl("bodyFatPercent"))
        assertFalse(json.containsKey("multiPacket"))
    }

    @Test
    fun bodyCompositionTruncatedAnyPositionReturnsNull() {
        val full = bytesOf(
            u16(0x1FFF),
            u16(235),
            ts(),
            ints(1),
            u16(1500),
            u16(405),
            u16(1000),
            u16(2000),
            u16(1500),
            u16(3000),
            u16(5000),
            u16(1540),
            u16(690),
        )
        for (n in 0 until full.size) {
            assertNull("len=$n", parseBody(full.copyOf(n)))
        }
    }

    /* --------------------------- uuid helpers --------------------------- */

    @Test
    fun serviceKeyForShortUuids() {
        assertEquals("weight", BleHealthCodec.serviceKeyForUuid("181d"))
        assertEquals("blood_pressure", BleHealthCodec.serviceKeyForUuid("1810"))
        assertEquals("body_composition", BleHealthCodec.serviceKeyForUuid("181b"))
    }

    @Test
    fun serviceKeyForUppercaseAndExpandedAndPrefixed() {
        assertEquals("weight", BleHealthCodec.serviceKeyForUuid("181D"))
        assertEquals("blood_pressure", BleHealthCodec.serviceKeyForUuid("00001810-0000-1000-8000-00805f9b34fb"))
        assertEquals("body_composition", BleHealthCodec.serviceKeyForUuid("0x181B"))
    }

    @Test
    fun serviceKeyForUnknownOrMalformedReturnsNull() {
        assertNull(BleHealthCodec.serviceKeyForUuid("180f"))
        assertNull(BleHealthCodec.serviceKeyForUuid("1234"))
        assertNull(BleHealthCodec.serviceKeyForUuid("zzzz"))
        assertNull(BleHealthCodec.serviceKeyForUuid(""))
        assertNull(BleHealthCodec.serviceKeyForUuid(null))
    }

    @Test
    fun measurementUuidExpandedForEachKind() {
        assertEquals("00002a9d-0000-1000-8000-00805f9b34fb", BleHealthCodec.measurementUuid("weight"))
        assertEquals("00002a35-0000-1000-8000-00805f9b34fb", BleHealthCodec.measurementUuid("blood_pressure"))
        assertEquals("00002a9c-0000-1000-8000-00805f9b34fb", BleHealthCodec.measurementUuid("body_composition"))
        assertNull(BleHealthCodec.measurementUuid("unknown"))
    }

    /* -------------------------- timestamp / dispatch -------------------- */

    @Test
    fun formatTimestampValidAndZeroPadded() {
        assertEquals("2026-11-12T08:30:45", BleHealthCodec.formatTimestamp(2026, 11, 12, 8, 30, 45))
        assertEquals("2026-01-02T03:04:05", BleHealthCodec.formatTimestamp(2026, 1, 2, 3, 4, 5))
        assertEquals("1582-01-01T00:00:00", BleHealthCodec.formatTimestamp(1582, 1, 1, 0, 0, 0))
        assertEquals("9999-12-31T23:59:59", BleHealthCodec.formatTimestamp(9999, 12, 31, 23, 59, 59))
    }

    @Test
    fun formatTimestampOutOfRangeReturnsNull() {
        assertNull(BleHealthCodec.formatTimestamp(1581, 1, 1, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(10000, 1, 1, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 0, 1, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 13, 1, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 1, 0, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 1, 32, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 1, 1, 24, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 1, 1, 0, 60, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 1, 1, 0, 0, 60))
    }

    @Test
    fun formatTimestampCalendarValidation() {
        assertNull(BleHealthCodec.formatTimestamp(2026, 2, 31, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 2, 29, 0, 0, 0))
        assertNull(BleHealthCodec.formatTimestamp(2026, 4, 31, 0, 0, 0))
        assertEquals("2024-02-29T00:00:00", BleHealthCodec.formatTimestamp(2024, 2, 29, 0, 0, 0))
        assertEquals("2026-02-28T00:00:00", BleHealthCodec.formatTimestamp(2026, 2, 28, 0, 0, 0))
    }

    @Test
    fun formatTimestampLeapYearCenturyBoundary() {
        assertNull(BleHealthCodec.formatTimestamp(1900, 2, 29, 0, 0, 0))
        assertEquals("1900-02-28T00:00:00", BleHealthCodec.formatTimestamp(1900, 2, 28, 0, 0, 0))
        assertEquals("2000-02-29T00:00:00", BleHealthCodec.formatTimestamp(2000, 2, 29, 0, 0, 0))
    }

    @Test
    fun formatTimestampLocaleIndependent() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar"))
            assertEquals("2026-11-12T08:30:45", BleHealthCodec.formatTimestamp(2026, 11, 12, 8, 30, 45))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun parseDispatchesByKindAndRejectsUnknown() {
        val weight = BleHealthCodec.parse("weight", bytesOf(ints(0x00), u16(1000)))
        assertNotNull(weight)
        assertEquals("weight", weight!!.str("type"))

        val bp = BleHealthCodec.parse("blood_pressure", bytesOf(ints(0x00), u16(120), u16(80), u16(93)))
        assertNotNull(bp)
        assertEquals("blood_pressure", bp!!.str("type"))

        val body = BleHealthCodec.parse("body_composition", bytesOf(u16(0x0000), u16(200)))
        assertNotNull(body)
        assertEquals("body_composition", body!!.str("type"))

        assertNull(BleHealthCodec.parse("unknown", ByteArray(8)))
        assertNull(BleHealthCodec.parse("weight", ByteArray(0)))
    }
}
