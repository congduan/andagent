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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R160：BthomeCodec / BtEnvSession 纯 JVM 单元测试。
 * 所有测试向量逐条取自 /tmp/bthome.txt（https://bthome.io/format/）的对象表。
 */
class BtEnvCodecTest {

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    /** 在对象字节前补上合法的 BTHome v2 Device Information（0x40：无加密、非触发、version=2）。 */
    private fun parseObj(vararg v: Int): BthomeResult = BthomeCodec.parse(bytes(0x40, *v))

    private fun one(result: BthomeResult): BthomeReading {
        assertTrue("expected ok, got ${result.reason}", result.ok)
        assertEquals("expected single measurement, got ${result.measurements}", 1, result.measurements.size)
        return result.measurements[0]
    }

    private fun bd(r: BthomeReading): BigDecimal = r.value as BigDecimal

    private fun assertDec(expected: String, actual: BigDecimal) {
        assertEquals("expected $expected but was $actual", 0, BigDecimal(expected).compareTo(actual))
    }

    private fun parseJson(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    // ---------- 载荷入口 / 版本 / 加密位 ----------

    @Test
    fun emptyPayloadFailsCleanly() {
        val r = BthomeCodec.parse(ByteArray(0))
        assertFalse(r.ok)
        assertEquals("empty", r.reason)
        assertEquals(0, r.bytesLeft)
        assertTrue(r.measurements.isEmpty())
        assertNull(r.version)
    }

    @Test
    fun officialFullExampleServiceData() {
        // 官方完整示例 020106 0B094449592D73656E736F72 0A16D2FC4002C40903BF13
        // service data 载荷（UUID 之后）：40 02C409 03BF13
        // 规格说明：0xC409 小端有符号 = 2500，×0.01 = 25.00°C；0x13BF = 5055，×0.01 = 50.55%
        val r = BthomeCodec.parse(bytes(0x40, 0x02, 0xC4, 0x09, 0x03, 0xBF, 0x13))
        assertTrue(r.ok)
        assertNull(r.reason)
        assertEquals(2, r.version)
        assertFalse(r.encrypted)
        assertFalse(r.triggerBased)
        assertEquals(2, r.measurements.size)
        val temp = r.measurements[0]
        assertEquals("0x02", temp.objectId)
        assertEquals("temperature", temp.name)
        assertDec("25.00", bd(temp))
        assertEquals("°C", temp.unit)
        val hum = r.measurements[1]
        assertEquals("0x03", hum.objectId)
        assertEquals("humidity", hum.name)
        assertDec("50.55", bd(hum))
        assertEquals("%", hum.unit)
    }

    @Test
    fun tableExampleTemperatureWithCa09Is2506() {
        val temp = one(parseObj(0x02, 0xCA, 0x09))
        assertEquals("temperature", temp.name)
        assertDec("25.06", bd(temp))
        assertEquals("°C", temp.unit)
    }

    @Test
    fun versionNotTwoRejected() {
        val v0 = BthomeCodec.parse(bytes(0x00, 0x02, 0xCA, 0x09))
        assertFalse(v0.ok)
        assertEquals("version_not_2", v0.reason)
        assertEquals(0, v0.version)
        assertTrue(v0.measurements.isEmpty())

        val v1 = BthomeCodec.parse(bytes(0x20, 0x02, 0xCA, 0x09))
        assertFalse(v1.ok)
        assertEquals("version_not_2", v1.reason)
        assertEquals(1, v1.version)

        val v3 = BthomeCodec.parse(bytes(0x60, 0x02, 0xCA, 0x09))
        assertFalse(v3.ok)
        assertEquals("version_not_2", v3.reason)
        assertEquals(3, v3.version)
        assertEquals(3, v3.bytesLeft)
    }

    @Test
    fun encryptedFlagRejectedWithoutDecrypt() {
        val r = BthomeCodec.parse(bytes(0x41, 0x02, 0xC4, 0x09))
        assertFalse(r.ok)
        assertEquals("encrypted", r.reason)
        assertTrue(r.encrypted)
        assertEquals(2, r.version)
        assertTrue(r.measurements.isEmpty())
        assertEquals(3, r.bytesLeft)
    }

    @Test
    fun triggerBasedFlagParsed() {
        val r = BthomeCodec.parse(bytes(0x44, 0x02, 0xCA, 0x09))
        assertTrue(r.ok)
        assertTrue(r.triggerBased)
        assertFalse(r.encrypted)
        assertDec("25.06", bd(one(r)))
    }

    @Test
    fun packetIdParsedButNotMeasurement() {
        val r = parseObj(0x00, 0x09)
        assertTrue(r.ok)
        assertEquals(9, r.packetId)
        assertTrue(r.measurements.isEmpty())
    }

    // ---------- Sensor data 对象表 ----------

    @Test
    fun temperatureAllVariants() {
        assertDec("25.06", bd(one(parseObj(0x02, 0xCA, 0x09))))
        assertDec("27.3", bd(one(parseObj(0x45, 0x11, 0x01))))
        assertDec("-22", bd(one(parseObj(0x57, 0xEA))))
        assertDec("-7.7", bd(one(parseObj(0x58, 0xEA))))
        for (r in listOf(
            one(parseObj(0x02, 0xCA, 0x09)),
            one(parseObj(0x45, 0x11, 0x01)),
            one(parseObj(0x57, 0xEA)),
            one(parseObj(0x58, 0xEA)),
        )) {
            assertEquals("temperature", r.name)
            assertEquals("°C", r.unit)
        }
    }

    @Test
    fun humidityVariants() {
        val h1 = one(parseObj(0x03, 0xBF, 0x13))
        assertEquals("humidity", h1.name)
        assertDec("50.55", bd(h1))
        assertEquals("%", h1.unit)
        val h2 = one(parseObj(0x2E, 0x23))
        assertEquals("humidity", h2.name)
        assertDec("35", bd(h2))
        assertEquals("%", h2.unit)
    }

    @Test
    fun pressureAndIlluminance() {
        val p = one(parseObj(0x04, 0x13, 0x8A, 0x01))
        assertEquals("pressure", p.name)
        assertDec("1008.83", bd(p))
        assertEquals("hPa", p.unit)

        val l = one(parseObj(0x05, 0x13, 0x8A, 0x14))
        assertEquals("illuminance", l.name)
        assertDec("13460.67", bd(l))
        assertEquals("lx", l.unit)
    }

    @Test
    fun co2AndTvoc() {
        val co2 = one(parseObj(0x12, 0xE2, 0x04))
        assertEquals("co2", co2.name)
        assertDec("1250", bd(co2))
        assertEquals("ppm", co2.unit)

        val tvoc = one(parseObj(0x13, 0x33, 0x01))
        assertEquals("tvoc", tvoc.name)
        assertDec("307", bd(tvoc))
        assertEquals("ug/m3", tvoc.unit)
    }

    @Test
    fun pm2_5AndPm10() {
        val pm25 = one(parseObj(0x0D, 0x12, 0x0C))
        assertEquals("pm2_5", pm25.name)
        assertDec("3090", bd(pm25))
        assertEquals("ug/m3", pm25.unit)

        val pm10 = one(parseObj(0x0E, 0x02, 0x1C))
        assertEquals("pm10", pm10.name)
        assertDec("7170", bd(pm10))
        assertEquals("ug/m3", pm10.unit)
    }

    @Test
    fun voltageCurrentPowerEnergy() {
        val v1 = one(parseObj(0x0C, 0x02, 0x0C))
        assertEquals("voltage", v1.name)
        assertDec("3.074", bd(v1))
        assertEquals("V", v1.unit)

        val v2 = one(parseObj(0x4A, 0x02, 0x0C))
        assertEquals("voltage", v2.name)
        assertDec("307.4", bd(v2))
        assertEquals("V", v2.unit)

        val c1 = one(parseObj(0x43, 0x4E, 0x34))
        assertEquals("current", c1.name)
        assertDec("13.39", bd(c1))
        assertEquals("A", c1.unit)

        val c2 = one(parseObj(0x5D, 0x02, 0xEA))
        assertEquals("current", c2.name)
        assertDec("-5.63", bd(c2))
        assertEquals("A", c2.unit)

        val p1 = one(parseObj(0x0B, 0x02, 0x1B, 0x00))
        assertEquals("power", p1.name)
        assertDec("69.14", bd(p1))
        assertEquals("W", p1.unit)

        val p2 = one(parseObj(0x5C, 0x02, 0xFB, 0xFF, 0xFF))
        assertEquals("power", p2.name)
        assertDec("-12.78", bd(p2))
        assertEquals("W", p2.unit)

        val e1 = one(parseObj(0x0A, 0x13, 0x8A, 0x14))
        assertEquals("energy", e1.name)
        assertDec("1346.067", bd(e1))
        assertEquals("kWh", e1.unit)

        val e2 = one(parseObj(0x4D, 0x12, 0x13, 0x8A, 0x14))
        assertEquals("energy", e2.name)
        assertDec("344593.170", bd(e2))
        assertEquals("kWh", e2.unit)
    }

    @Test
    fun distanceDurationRotationSpeedMass() {
        val dmm = one(parseObj(0x40, 0x0C, 0x00))
        assertEquals("distance_mm", dmm.name)
        assertDec("12", bd(dmm))
        assertEquals("mm", dmm.unit)

        val dm = one(parseObj(0x41, 0x4E, 0x00))
        assertEquals("distance_m", dm.name)
        assertDec("7.8", bd(dm))
        assertEquals("m", dm.unit)

        val dur = one(parseObj(0x42, 0x4E, 0x34, 0x00))
        assertEquals("duration", dur.name)
        assertDec("13.390", bd(dur))
        assertEquals("s", dur.unit)

        val rot = one(parseObj(0x3F, 0x02, 0x0C))
        assertEquals("rotation", rot.name)
        assertDec("307.4", bd(rot))
        assertEquals("°", rot.unit)

        val rs = one(parseObj(0x61, 0xAC, 0x0D))
        assertEquals("rotational_speed", rs.name)
        assertDec("3500", bd(rs))
        assertEquals("rpm", rs.unit)

        val sp = one(parseObj(0x44, 0x4E, 0x34))
        assertEquals("speed", sp.name)
        assertDec("133.90", bd(sp))
        assertEquals("m/s", sp.unit)

        val sps = one(parseObj(0x62, 0x40, 0x99, 0xDF, 0xFF))
        assertEquals("speed_signed", sps.name)
        assertDec("-2.123456", bd(sps))
        assertEquals("m/s", sps.unit)

        val mk = one(parseObj(0x06, 0x5E, 0x1F))
        assertEquals("mass_kg", mk.name)
        assertDec("80.3", bd(mk))
        assertEquals("kg", mk.unit)

        val ml = one(parseObj(0x07, 0x3E, 0x1D))
        assertEquals("mass_lb", ml.name)
        assertDec("74.86", bd(ml))
        assertEquals("lb", ml.unit)
    }

    @Test
    fun moistureUvFrequencyConductivity() {
        val m1 = one(parseObj(0x14, 0x02, 0x0C))
        assertEquals("moisture", m1.name)
        assertDec("30.74", bd(m1))
        assertEquals("%", m1.unit)

        val m2 = one(parseObj(0x2F, 0x23))
        assertEquals("moisture", m2.name)
        assertDec("35", bd(m2))
        assertEquals("%", m2.unit)

        val uv = one(parseObj(0x46, 0x32))
        assertEquals("uv_index", uv.name)
        assertDec("5.0", bd(uv))
        assertNull(uv.unit)

        val f = one(parseObj(0x66, 0x8A, 0x13))
        assertEquals("frequency", f.name)
        assertDec("50.02", bd(f))
        assertEquals("Hz", f.unit)

        val cond = one(parseObj(0x56, 0xE8, 0x03))
        assertEquals("conductivity", cond.name)
        assertDec("1000", bd(cond))
        assertEquals("µS/cm", cond.unit)
    }

    @Test
    fun gasWaterVolumeAndFlow() {
        val g1 = one(parseObj(0x4B, 0x13, 0x8A, 0x14))
        assertEquals("gas", g1.name)
        assertDec("1346.067", bd(g1))
        assertEquals("m3", g1.unit)

        val g2 = one(parseObj(0x4C, 0x41, 0x01, 0x8A, 0x01))
        assertEquals("gas", g2.name)
        assertDec("25821.505", bd(g2))
        assertEquals("m3", g2.unit)

        val w = one(parseObj(0x4F, 0x87, 0x56, 0x2A, 0x01))
        assertEquals("water", w.name)
        assertDec("19551.879", bd(w))
        assertEquals("L", w.unit)

        val v32 = one(parseObj(0x4E, 0x87, 0x56, 0x2A, 0x01))
        assertEquals("volume", v32.name)
        assertDec("19551.879", bd(v32))
        assertEquals("L", v32.unit)

        val v16d = one(parseObj(0x47, 0x87, 0x56))
        assertEquals("volume", v16d.name)
        assertDec("2215.1", bd(v16d))
        assertEquals("L", v16d.unit)

        val v16i = one(parseObj(0x48, 0xDC, 0x87))
        assertEquals("volume", v16i.name)
        assertDec("34780", bd(v16i))
        assertEquals("mL", v16i.unit)

        val vs = one(parseObj(0x55, 0x87, 0x56, 0x2A, 0x01))
        assertEquals("volume_storage", vs.name)
        assertDec("19551.879", bd(vs))
        assertEquals("L", vs.unit)

        val vf = one(parseObj(0x49, 0xDC, 0x87))
        assertEquals("volume_flow_rate", vf.name)
        assertDec("34.780", bd(vf))
        assertEquals("m3/hr", vf.unit)
    }

    @Test
    fun countsAllWidths() {
        val c8 = one(parseObj(0x09, 0x60))
        assertEquals("count", c8.name)
        assertDec("96", bd(c8))
        assertNull(c8.unit)

        val c16 = one(parseObj(0x3D, 0x09, 0x60))
        assertEquals("count", c16.name)
        assertDec("24585", bd(c16))

        val c32 = one(parseObj(0x3E, 0x2A, 0x2C, 0x09, 0x60))
        assertEquals("count", c32.name)
        assertDec("1611213866", bd(c32))

        val s8 = one(parseObj(0x59, 0xEA))
        assertEquals("count", s8.name)
        assertDec("-22", bd(s8))

        val s16 = one(parseObj(0x5A, 0xEA, 0xEA))
        assertEquals("count", s16.name)
        assertDec("-5398", bd(s16))

        val s32 = one(parseObj(0x5B, 0xEA, 0x02, 0x34, 0xEA))
        assertEquals("count", s32.name)
        assertDec("-365690134", bd(s32))
    }

    @Test
    fun accelerationSignedAndUnsignedAndGyro() {
        val a = one(parseObj(0x51, 0x87, 0x56))
        assertEquals("acceleration", a.name)
        assertDec("22.151", bd(a))
        assertEquals("m/s²", a.unit)

        val asigned = one(parseObj(0x63, 0x00, 0x57, 0xD0, 0xFF))
        assertEquals("acceleration_signed", asigned.name)
        assertDec("-3.123456", bd(asigned))
        assertEquals("m/s²", asigned.unit)

        val gyro = one(parseObj(0x52, 0x87, 0x56))
        assertEquals("gyroscope", gyro.name)
        assertDec("22.151", bd(gyro))
        assertEquals("°/s", gyro.unit)
    }

    @Test
    fun directionPrecipitationProgressDewpoint() {
        val dir = one(parseObj(0x5E, 0x9F, 0x8C))
        assertEquals("direction", dir.name)
        assertDec("359.99", bd(dir))
        assertEquals("°", dir.unit)

        val precip = one(parseObj(0x5F, 0xA0, 0x0F))
        assertEquals("precipitation", precip.name)
        assertDec("400.0", bd(precip))
        assertEquals("mm", precip.unit)

        val prog = one(parseObj(0x67, 0x41))
        assertEquals("progress", prog.name)
        assertDec("65", bd(prog))
        assertEquals("%", prog.unit)

        val dew = one(parseObj(0x08, 0xCA, 0x06))
        assertEquals("dewpoint", dew.name)
        assertDec("17.38", bd(dew))
        assertEquals("°C", dew.unit)
    }

    @Test
    fun channelSettingsRevisionBattery() {
        val ch = one(parseObj(0x60, 0x01))
        assertEquals("channel", ch.name)
        assertDec("1", bd(ch))
        assertNull(ch.unit)

        val sr = one(parseObj(0x65, 0x03))
        assertEquals("settings_revision", sr.name)
        assertDec("3", bd(sr))
        assertNull(sr.unit)

        val bat = one(parseObj(0x01, 0x61))
        assertEquals("battery", bat.name)
        assertDec("97", bd(bat))
        assertEquals("%", bat.unit)
    }

    @Test
    fun lightLevelEnumStrings() {
        val dark = one(parseObj(0x64, 0x00))
        assertEquals("light_level", dark.name)
        assertEquals("dark", dark.value)
        assertNull(dark.unit)

        val twilight = one(parseObj(0x64, 0x01))
        assertEquals("light_level", twilight.name)
        assertEquals("twilight", twilight.value)

        val bright = one(parseObj(0x64, 0x02))
        assertEquals("light_level", bright.name)
        assertEquals("bright", bright.value)
    }

    @Test
    fun lightLevelOutOfRangeStopsParsing() {
        val r = parseObj(0x64, 0x03, 0x02, 0xCA, 0x09)
        assertFalse(r.ok)
        assertEquals("invalid_value", r.reason)
        assertEquals(0x64, r.invalidValueId)
        assertTrue(r.measurements.isEmpty())
        assertEquals(5, r.bytesLeft)
    }

    @Test
    fun textVariableLength() {
        val r = parseObj(0x53, 0x0C, 0x48, 0x65, 0x6C, 0x6C, 0x6F, 0x20, 0x57, 0x6F, 0x72, 0x6C, 0x64, 0x21)
        val t = one(r)
        assertEquals("0x53", t.objectId)
        assertEquals("text", t.name)
        assertEquals("Hello World!", t.value)
        assertNull(t.unit)
    }

    @Test
    fun rawVariableLength() {
        val r = parseObj(0x54, 0x0C, 0x48, 0x65, 0x6C, 0x6C, 0x6F, 0x20, 0x57, 0x6F, 0x72, 0x6C, 0x64, 0x21)
        val t = one(r)
        assertEquals("0x54", t.objectId)
        assertEquals("raw", t.name)
        assertEquals("48656c6c6f20576f726c6421", t.value)
        assertNull(t.unit)
    }

    @Test
    fun textAndRawLengthErrors() {
        val tooLong = parseObj(0x53, 0x0C, 0x48, 0x65)
        assertFalse(tooLong.ok)
        assertEquals("invalid_length", tooLong.reason)

        val missingLen = parseObj(0x53)
        assertFalse(missingLen.ok)
        assertEquals("truncated", missingLen.reason)
        assertTrue(missingLen.truncated)

        val rawTooLong = parseObj(0x54, 0x05, 0x01)
        assertFalse(rawTooLong.ok)
        assertEquals("invalid_length", rawTooLong.reason)
    }

    @Test
    fun deviceInfoOnlyPayloadIsTruncated() {
        for (payload in listOf(bytes(0x40), bytes(0x44))) {
            val r = BthomeCodec.parse(payload)
            assertFalse(r.ok)
            assertEquals("truncated", r.reason)
            assertTrue(r.truncated)
            // 设备信息字节已消费，其后没有任何对象字节可解析 → bytesLeft 0
            assertEquals(0, r.bytesLeft)
            assertTrue(r.measurements.isEmpty())
        }

        // 仅含 packet id 的包仍应成功（0x00 是对象）
        val withPacketId = BthomeCodec.parse(bytes(0x40, 0x00, 0x05))
        assertTrue(withPacketId.ok)
        assertEquals(5, withPacketId.packetId)
        assertTrue(withPacketId.measurements.isEmpty())
    }

    @Test
    fun invalidUtf8TextStopsParsing() {
        val bad = BthomeCodec.parse(bytes(0x40, 0x53, 0x01, 0xFF))
        assertFalse(bad.ok)
        assertEquals("invalid_value", bad.reason)
        assertEquals(0x53, bad.invalidValueId)
        assertFalse(bad.truncated)
        assertEquals(3, bad.bytesLeft)
        assertTrue(bad.measurements.isEmpty())

        val afterTemp = BthomeCodec.parse(bytes(0x40, 0x02, 0xC4, 0x09, 0x53, 0x01, 0xFF))
        assertFalse(afterTemp.ok)
        assertEquals("invalid_value", afterTemp.reason)
        assertEquals(0x53, afterTemp.invalidValueId)
        assertEquals(3, afterTemp.bytesLeft)
        assertEquals(1, afterTemp.measurements.size)
        assertEquals("temperature", afterTemp.measurements[0].name)
        assertDec("25.00", bd(afterTemp.measurements[0]))

        val valid = one(BthomeCodec.parse(bytes(0x40, 0x53, 0x02, 0xC3, 0xA9)))
        assertEquals("text", valid.name)
        assertEquals("é", valid.value)
    }

    @Test
    fun timestampEpochReturnsUtcDatetime() {
        val r = parseObj(0x50, 0x5D, 0x39, 0x61, 0x64)
        val t = one(r)
        assertEquals("timestamp", t.name)
        assertEquals("2023-05-14T19:41:17Z", t.value)
        assertNull(t.unit)
    }

    // ---------- Device 表 ----------

    @Test
    fun deviceTypeIdAndFirmwareVersions() {
        val dt = parseObj(0xF0, 0x01, 0x00)
        assertTrue(dt.ok)
        assertEquals(1, dt.deviceTypeId)
        assertTrue(dt.measurements.isEmpty())

        val fw1 = parseObj(0xF1, 0x00, 0x01, 0x02, 0x04)
        assertTrue(fw1.ok)
        assertEquals("4.2.1.0", fw1.firmware)
        assertTrue(fw1.measurements.isEmpty())

        val fw2 = parseObj(0xF2, 0x00, 0x01, 0x06)
        assertTrue(fw2.ok)
        assertEquals("6.1.0", fw2.firmware)
        assertTrue(fw2.measurements.isEmpty())
    }

    // ---------- Binary Sensor data 表 ----------

    @Test
    fun binarySensorsAllIds() {
        val sensors = listOf(
            0x0F to "generic_boolean",
            0x10 to "power",
            0x11 to "opening",
            0x15 to "battery",
            0x16 to "battery_charging",
            0x17 to "carbon_monoxide",
            0x18 to "cold",
            0x19 to "connectivity",
            0x1A to "door",
            0x1B to "garage_door",
            0x1C to "gas",
            0x1D to "heat",
            0x1E to "light",
            0x1F to "lock",
            0x20 to "moisture",
            0x21 to "motion",
            0x22 to "moving",
            0x23 to "occupancy",
            0x24 to "plug",
            0x25 to "presence",
            0x26 to "problem",
            0x27 to "running",
            0x28 to "safety",
            0x29 to "smoke",
            0x2A to "sound",
            0x2B to "tamper",
            0x2C to "vibration",
            0x2D to "window",
        )
        for ((id, name) in sensors) {
            val off = one(parseObj(id, 0x00))
            assertEquals(name, off.name)
            assertEquals(false, off.value)
            assertNull(off.unit)

            val on = one(parseObj(id, 0x01))
            assertEquals(name, on.name)
            assertEquals(true, on.value)
            assertNull(on.unit)
        }
    }

    @Test
    fun binarySensorInvalidValueStopsParsing() {
        val r = parseObj(0x15, 0x02, 0x02, 0xCA, 0x09)
        assertFalse(r.ok)
        assertEquals("invalid_boolean", r.reason)
        assertEquals(0x15, r.invalidValueId)
        assertTrue(r.measurements.isEmpty())
        assertEquals(5, r.bytesLeft)
    }

    // ---------- Events 表 ----------

    @Test
    fun eventButtonAllKnown() {
        val cases = listOf(
            0x01 to "press",
            0x02 to "double_press",
            0x03 to "triple_press",
            0x04 to "long_press",
            0x05 to "long_double_press",
            0x06 to "long_triple_press",
            0x80 to "hold_press",
            0x81 to "hold_release",
        )
        for ((ev, label) in cases) {
            val r = one(parseObj(0x3A, ev))
            assertEquals("event_button", r.name)
            assertEquals(label, r.value)
            assertNull(r.unit)
        }
    }

    @Test
    fun eventButtonNoneProducesNoReading() {
        val none = parseObj(0x3A, 0x00)
        assertTrue(none.ok)
        assertTrue(none.measurements.isEmpty())

        // 3A00 3A01：第一个按钮 None 不输出但占同名序号，第二个按钮 press 输出为 event_button_2
        val second = parseObj(0x3A, 0x00, 0x3A, 0x01)
        assertTrue(second.ok)
        assertEquals(1, second.measurements.size)
        assertEquals("event_button_2", second.measurements[0].name)
        assertEquals("press", second.measurements[0].value)

        // 单独一个 None 事件仍无读数
        val solo = parseObj(0x3A, 0x00)
        assertTrue(solo.ok)
        assertTrue(solo.measurements.isEmpty())
    }

    @Test
    fun invalidValueReasons() {
        val button = parseObj(0x3A, 0x07)
        assertFalse(button.ok)
        assertEquals("invalid_value", button.reason)
        assertEquals(0x3A, button.invalidValueId)
        assertTrue(button.measurements.isEmpty())

        val dimmer = parseObj(0x3C, 0x03, 0x01)
        assertFalse(dimmer.ok)
        assertEquals("invalid_value", dimmer.reason)
        assertEquals(0x3C, dimmer.invalidValueId)
        assertTrue(dimmer.measurements.isEmpty())
    }

    @Test
    fun eventCommand() {
        assertEquals("off", one(parseObj(0x3B, 0x00, 0x00)).value)
        assertEquals("on", one(parseObj(0x3B, 0x00, 0x01)).value)
        assertEquals("toggle", one(parseObj(0x3B, 0x00, 0x02)).value)
        val up = one(parseObj(0x3B, 0x01, 0x03, 0x05))
        assertEquals("event_command", up.name)
        assertEquals("step up 5 steps", up.value)
        val down = one(parseObj(0x3B, 0x01, 0x04, 0x05))
        assertEquals("event_command", down.name)
        assertEquals("step down 5 steps", down.value)
    }

    @Test
    fun eventCommandInvalidLengthOrTruncated() {
        val badLen = parseObj(0x3B, 0x20, 0x00)
        assertFalse(badLen.ok)
        assertEquals("invalid_length", badLen.reason)

        val missingArg = parseObj(0x3B, 0x01, 0x03)
        assertFalse(missingArg.ok)
        assertEquals("truncated", missingArg.reason)
        assertTrue(missingArg.truncated)

        val missingOpcode = parseObj(0x3B, 0x00)
        assertFalse(missingOpcode.ok)
        assertEquals("truncated", missingOpcode.reason)
        assertTrue(missingOpcode.truncated)
    }

    @Test
    fun eventDimmer() {
        val none = parseObj(0x3C, 0x00, 0x00)
        assertTrue(none.ok)
        assertTrue(none.measurements.isEmpty())

        val left = one(parseObj(0x3C, 0x01, 0x03))
        assertEquals("event_dimmer", left.name)
        assertEquals("rotate left 3 steps", left.value)
        assertNull(left.unit)

        val right = one(parseObj(0x3C, 0x02, 0x0A))
        assertEquals("event_dimmer", right.name)
        assertEquals("rotate right 10 steps", right.value)

        // 0x3C 0x00 None 占同名序号：第二个 dimmer 输出为 event_dimmer_2
        val afterNone = one(parseObj(0x3C, 0x00, 0x00, 0x3C, 0x01, 0x03))
        assertEquals("event_dimmer_2", afterNone.name)
        assertEquals("rotate left 3 steps", afterNone.value)
    }

    // ---------- 截断 / 未知对象 / 同名后缀 ----------

    @Test
    fun truncatedFixedSizeObjects() {
        val cases = listOf(
            parseObj(0x02),
            parseObj(0x02, 0xC4),
            parseObj(0x04, 0x13, 0x8A),
            parseObj(0x3A),
            parseObj(0x3C, 0x01),
            parseObj(0x3B),
            parseObj(0x3B, 0x01),
            parseObj(0x50, 0x5D, 0x39),
            parseObj(0xF1, 0x00, 0x01, 0x02),
        )
        for (r in cases) {
            assertFalse("should fail: $r", r.ok)
            assertEquals("truncated", r.reason)
            assertTrue(r.truncated)
        }
    }

    @Test
    fun unsupportedObjectIdStopsAndKeepsPrevious() {
        // 0x77 未知：温度已解出，后续湿度不再解析
        val r = parseObj(0x02, 0xCA, 0x09, 0x77, 0x03, 0xBF, 0x13)
        assertFalse(r.ok)
        assertEquals("unsupported_object", r.reason)
        assertEquals(0x77, r.unsupportedId)
        assertEquals(1, r.measurements.size)
        assertEquals("temperature", r.measurements[0].name)
        assertDec("25.06", bd(r.measurements[0]))
        assertEquals(4, r.bytesLeft)
    }

    @Test
    fun multipleSameNameGetsSuffix() {
        val temps = parseObj(0x02, 0xC4, 0x09, 0x02, 0xC4, 0x09, 0x02, 0xC4, 0x09)
        assertTrue(temps.ok)
        assertEquals(3, temps.measurements.size)
        assertEquals("temperature", temps.measurements[0].name)
        assertEquals("temperature_2", temps.measurements[1].name)
        assertEquals("temperature_3", temps.measurements[2].name)

        val hums = parseObj(0x03, 0xBF, 0x13, 0x03, 0xBF, 0x13)
        assertTrue(hums.ok)
        assertEquals("humidity", hums.measurements[0].name)
        assertEquals("humidity_2", hums.measurements[1].name)
    }

    // ---------- BtEnvSession ----------

    private val temp2506 = BthomeCodec.parse(bytes(0x40, 0x02, 0xCA, 0x09))
    private val temp2500 = BthomeCodec.parse(bytes(0x40, 0x02, 0xC4, 0x09))
    private val hum5055 = BthomeCodec.parse(bytes(0x40, 0x03, 0xBF, 0x13))

    @Test
    fun sessionMergesByMacAndOverwritesLatest() {
        val session = BtEnvSession()
        session.accept(" aa:bb:cc:dd:ee:01 ", "sensor-a", -70, 100L, temp2506)
        session.accept("AA:BB:CC:DD:EE:01", "sensor-b", -55, 900L, hum5055)

        val root = parseJson(session.finish(8000))
        assertEquals(1, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, root["envDeviceCount"]!!.jsonPrimitive.int)
        assertEquals(0, root["duplicates"]!!.jsonPrimitive.int)
        val d = root["devices"]!!.jsonArray[0].jsonObject
        assertEquals("AA:BB:CC:DD:EE:01", d["mac"]!!.jsonPrimitive.content)
        assertEquals("sensor-b", d["name"]!!.jsonPrimitive.content)
        assertEquals(-55, d["bestRssi"]!!.jsonPrimitive.int)
        assertEquals(-70, d["minRssi"]!!.jsonPrimitive.int)
        assertEquals(-55, d["lastRssi"]!!.jsonPrimitive.int)
        assertEquals(2, d["sightings"]!!.jsonPrimitive.int)
        assertEquals(100L, d["firstSeenMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(900L, d["lastSeenMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(0, d["parseErrors"]!!.jsonPrimitive.int)

        val ms = d["measurements"]!!.jsonArray
        assertEquals(2, ms.size)
        assertEquals("temperature", ms[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("25.06", ms[0].jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("°C", ms[0].jsonObject["unit"]!!.jsonPrimitive.content)
        assertEquals("humidity", ms[1].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("50.55", ms[1].jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("%", ms[1].jsonObject["unit"]!!.jsonPrimitive.content)
    }

    @Test
    fun sessionLatestValueOverwritesSameName() {
        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, temp2506)
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 200L, temp2500)
        val d = parseJson(session.finish(8000))["devices"]!!.jsonArray[0].jsonObject
        val ms = d["measurements"]!!.jsonArray
        assertEquals(1, ms.size)
        assertEquals("temperature", ms[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(0, BigDecimal("25.00").compareTo(BigDecimal(ms[0].jsonObject["value"]!!.jsonPrimitive.content)))
        assertEquals(2, d["sightings"]!!.jsonPrimitive.int)
    }

    @Test
    fun sessionPacketIdDedupAndChange() {
        val p1Temp25 = BthomeCodec.parse(bytes(0x40, 0x00, 0x01, 0x02, 0xCA, 0x09))
        val p1Temp25dup = BthomeCodec.parse(bytes(0x40, 0x00, 0x01, 0x02, 0xC4, 0x09))
        val p2Temp25dup = BthomeCodec.parse(bytes(0x40, 0x00, 0x02, 0x02, 0xC4, 0x09))

        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, p1Temp25)
        session.accept("AA:BB:CC:DD:EE:01", null, -50, 200L, p1Temp25dup)

        val afterDup = parseJson(session.finish(8000))
        assertEquals(1, afterDup["duplicates"]!!.jsonPrimitive.int)
        val d = afterDup["devices"]!!.jsonArray[0].jsonObject
        assertEquals(1, d["packetId"]!!.jsonPrimitive.int)
        assertEquals(2, d["sightings"]!!.jsonPrimitive.int)
        // 重复 packet id：读数保持第一帧 25.06，不被第二帧 25.00 覆盖
        assertEquals("25.06", d["measurements"]!!.jsonArray[0].jsonObject["value"]!!.jsonPrimitive.content)

        val session2 = BtEnvSession()
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, p1Temp25)
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 200L, p1Temp25dup)
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 300L, p2Temp25dup)
        val root2 = parseJson(session2.finish(8000))
        assertEquals(1, root2["duplicates"]!!.jsonPrimitive.int)
        val d2 = root2["devices"]!!.jsonArray[0].jsonObject
        assertEquals(2, d2["packetId"]!!.jsonPrimitive.int)
        assertEquals(3, d2["sightings"]!!.jsonPrimitive.int)
        // packetId 变化后更新读数为 25.00
        assertEquals(0, BigDecimal("25.00").compareTo(
            BigDecimal(d2["measurements"]!!.jsonArray[0].jsonObject["value"]!!.jsonPrimitive.content)
        ))
    }

    @Test
    fun sessionNullPacketIdDoesNotDedup() {
        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, temp2506)
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 200L, temp2500)
        val root = parseJson(session.finish(8000))
        assertEquals(0, root["duplicates"]!!.jsonPrimitive.int)
        val d = root["devices"]!!.jsonArray[0].jsonObject
        assertEquals(1, d["measurements"]!!.jsonArray.size)
        assertEquals(0, BigDecimal("25.00").compareTo(
            BigDecimal(d["measurements"]!!.jsonArray[0].jsonObject["value"]!!.jsonPrimitive.content)
        ))
        assertTrue(d["packetId"] is JsonNull)
    }

    @Test
    fun sessionEncryptedDeviceCountsEnvAndParseErrors() {
        val enc = BthomeCodec.parse(bytes(0x41, 0x02, 0xC4, 0x09))
        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", "enc", -60, 100L, enc)
        session.accept("AA:BB:CC:DD:EE:01", "enc", -55, 200L, enc)

        val root = parseJson(session.finish(8000))
        assertEquals(1, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, root["envDeviceCount"]!!.jsonPrimitive.int)
        val d = root["devices"]!!.jsonArray[0].jsonObject
        assertEquals(true, d["encrypted"]!!.jsonPrimitive.boolean)
        assertEquals(2, d["parseErrors"]!!.jsonPrimitive.int)
        assertTrue(d["measurements"]!!.jsonArray.isEmpty())
        assertNull(root["guide"])
    }

    @Test
    fun sessionDevicesSeenVsEnvDeviceCountAndGuide() {
        val session = BtEnvSession()
        // 非 0xFCD2 广播：result=null，只计入 devicesSeen
        session.accept("AA:BB:CC:DD:EE:01", "other", -60, 100L, null)
        session.accept("AA:BB:CC:DD:EE:02", "other2", -65, 100L, null)
        val noEnv = parseJson(session.finish(8000))
        assertEquals(2, noEnv["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(0, noEnv["envDeviceCount"]!!.jsonPrimitive.int)
        assertTrue(noEnv["devices"]!!.jsonArray.isEmpty())
        assertNotNull(noEnv["guide"])
        assertTrue(noEnv["guide"]!!.jsonPrimitive.content.contains("BTHome v2"))

        val session2 = BtEnvSession()
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, null)
        session2.accept("AA:BB:CC:DD:EE:02", null, -60, 100L, temp2506)
        val withEnv = parseJson(session2.finish(8000))
        assertEquals(2, withEnv["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, withEnv["envDeviceCount"]!!.jsonPrimitive.int)
        assertNull(withEnv["guide"])
    }

    @Test
    fun sessionEmptyReportsGuide() {
        val session = BtEnvSession()
        val root = parseJson(session.finish(5000))
        assertEquals(5000, root["scannedMs"]!!.jsonPrimitive.int)
        assertEquals(0, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(0, root["envDeviceCount"]!!.jsonPrimitive.int)
        assertEquals(0, root["duplicates"]!!.jsonPrimitive.int)
        assertEquals(0, root["devices"]!!.jsonArray.size)
        assertNotNull(root["guide"])
        assertTrue(root["limits"]!!.jsonArray.size >= 5)
    }

    @Test
    fun sessionSortingByBestRssiThenSightingsThenMac() {
        val session = BtEnvSession()
        session.accept("AA:00:00:00:00:01", null, -60, 10L, temp2506)
        session.accept("AA:00:00:00:00:02", null, -50, 10L, temp2506)
        session.accept("AA:00:00:00:00:03", null, -60, 10L, temp2506)
        session.accept("AA:00:00:00:00:03", null, -60, 20L, temp2506)

        val devices = parseJson(session.finish(8000))["devices"]!!.jsonArray
        assertEquals(3, devices.size)
        assertEquals("AA:00:00:00:00:02", devices[0].jsonObject["mac"]!!.jsonPrimitive.content)
        // 同为 -60：sightings=2 的 03 在 sightings=1 的 01 之前
        assertEquals("AA:00:00:00:00:03", devices[1].jsonObject["mac"]!!.jsonPrimitive.content)
        assertEquals("AA:00:00:00:00:01", devices[2].jsonObject["mac"]!!.jsonPrimitive.content)

        val tie = BtEnvSession()
        tie.accept("AA:00:00:00:00:0B", null, -60, 10L, temp2506)
        tie.accept("AA:00:00:00:00:0A", null, -60, 10L, temp2506)
        val tied = parseJson(tie.finish(8000))["devices"]!!.jsonArray
        assertEquals("AA:00:00:00:00:0A", tied[0].jsonObject["mac"]!!.jsonPrimitive.content)
        assertEquals("AA:00:00:00:00:0B", tied[1].jsonObject["mac"]!!.jsonPrimitive.content)
    }

    @Test
    fun sessionMacNormalizationAndUnknownFallback() {
        val session = BtEnvSession()
        session.accept(" aa:bb:cc:dd:ee:01 ", null, -60, 100L, temp2506)
        session.accept("AA:BB:CC:DD:EE:01", null, -58, 200L, temp2506)
        session.accept(null, null, -70, 300L, temp2506)
        session.accept("   ", null, -72, 400L, temp2506)

        val root = parseJson(session.finish(8000))
        assertEquals(2, root["envDeviceCount"]!!.jsonPrimitive.int)
        assertEquals(1, root["devicesSeen"]!!.jsonPrimitive.int)
        val devices = root["devices"]!!.jsonArray
        val unknown = devices.firstOrNull {
            it.jsonObject["mac"]!!.jsonPrimitive.content == "unknown"
        }
        assertNotNull(unknown)
        assertEquals(2, unknown!!.jsonObject["sightings"]!!.jsonPrimitive.int)
        assertEquals(-70, unknown.jsonObject["bestRssi"]!!.jsonPrimitive.int)
        assertEquals(-72, unknown.jsonObject["minRssi"]!!.jsonPrimitive.int)
    }

    @Test
    fun sessionFinishClosesAndIgnoresLateCallbacks() {
        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, temp2506)
        val first = parseJson(session.finish(8000))
        assertEquals(1, first["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, first["envDeviceCount"]!!.jsonPrimitive.int)

        session.accept("AA:BB:CC:DD:EE:02", null, -50, 200L, temp2506)
        session.noteHandlerError()
        val second = parseJson(session.finish(8000))
        assertEquals(1, second["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, second["envDeviceCount"]!!.jsonPrimitive.int)
        assertEquals(1, second["devices"]!!.jsonArray.size)
        assertNull(second["handlerErrors"])
    }

    @Test
    fun sessionHandlerErrorsOnlyWhenPositive() {
        val clean = BtEnvSession()
        clean.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, temp2506)
        assertNull(parseJson(clean.finish(8000))["handlerErrors"])

        val dirty = BtEnvSession()
        dirty.noteHandlerError()
        dirty.noteHandlerError()
        dirty.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, temp2506)
        val root = parseJson(dirty.finish(8000))
        assertEquals(2, root["handlerErrors"]!!.jsonPrimitive.int)
        assertEquals(1, root["envDeviceCount"]!!.jsonPrimitive.int)
    }

    @Test
    fun sessionJsonContainsAllDeviceAndMeasurementFields() {
        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", "sensor", -60, 100L, temp2506)
        val root = parseJson(session.finish(8000))
        for (key in listOf(
            "scannedMs", "devicesSeen", "envDeviceCount", "duplicates", "devices", "limits",
        )) {
            assertTrue("missing $key", root.containsKey(key))
        }
        val d = root["devices"]!!.jsonArray[0].jsonObject
        for (key in listOf(
            "mac", "name", "bestRssi", "lastRssi", "minRssi", "sightings",
            "firstSeenMs", "lastSeenMs", "encrypted", "triggerBased", "packetId",
            "measurements", "parseErrors",
        )) {
            assertTrue("missing $key", d.containsKey(key))
        }
        val m = d["measurements"]!!.jsonArray[0].jsonObject
        for (key in listOf("name", "value", "unit")) {
            assertTrue("missing $key", m.containsKey(key))
        }
        val limits = root["limits"]!!.jsonArray
        assertEquals(5, limits.size)
        assertTrue(limits.any { it.jsonPrimitive.content.contains("0xFE95") })
        assertTrue(limits.any { it.jsonPrimitive.content.contains("未知 object id") })
        assertTrue(limits.any { it.jsonPrimitive.content.contains("RSSI") })
        assertTrue(limits.any { it.jsonPrimitive.content.contains("最新一帧") })
    }

    // ---------- 逐项拆分的规格示例断言 ----------

    @Test
    fun temperatureSint8FactorOne() {
        val r = one(parseObj(0x57, 0xEA))
        assertEquals("temperature", r.name)
        assertDec("-22", bd(r))
        assertEquals("°C", r.unit)
    }

    @Test
    fun temperatureSint8Factor035() {
        val r = one(parseObj(0x58, 0xEA))
        assertEquals("temperature", r.name)
        assertDec("-7.7", bd(r))
        assertEquals("°C", r.unit)
    }

    @Test
    fun temperatureSint16Factor01() {
        val r = one(parseObj(0x45, 0x11, 0x01))
        assertEquals("temperature", r.name)
        assertDec("27.3", bd(r))
        assertEquals("°C", r.unit)
    }

    @Test
    fun temperatureSint16Factor001() {
        val r = one(parseObj(0x02, 0xCA, 0x09))
        assertEquals("temperature", r.name)
        assertDec("25.06", bd(r))
        assertEquals("°C", r.unit)
    }

    @Test
    fun voltageLowScale() {
        val r = one(parseObj(0x0C, 0x02, 0x0C))
        assertEquals("voltage", r.name)
        assertDec("3.074", bd(r))
        assertEquals("V", r.unit)
    }

    @Test
    fun voltageHighScale() {
        val r = one(parseObj(0x4A, 0x02, 0x0C))
        assertEquals("voltage", r.name)
        assertDec("307.4", bd(r))
        assertEquals("V", r.unit)
    }

    @Test
    fun powerUnsignedAndSigned() {
        val p = one(parseObj(0x0B, 0x02, 0x1B, 0x00))
        assertEquals("power", p.name)
        assertDec("69.14", bd(p))
        assertEquals("W", p.unit)

        val ps = one(parseObj(0x5C, 0x02, 0xFB, 0xFF, 0xFF))
        assertEquals("power", ps.name)
        assertDec("-12.78", bd(ps))
        assertEquals("W", ps.unit)
    }

    @Test
    fun energyBothWidths() {
        val e24 = one(parseObj(0x0A, 0x13, 0x8A, 0x14))
        assertEquals("energy", e24.name)
        assertDec("1346.067", bd(e24))
        assertEquals("kWh", e24.unit)

        val e32 = one(parseObj(0x4D, 0x12, 0x13, 0x8A, 0x14))
        assertEquals("energy", e32.name)
        assertDec("344593.170", bd(e32))
        assertEquals("kWh", e32.unit)
    }

    @Test
    fun volumeStorageAndFlowRate() {
        val vs = one(parseObj(0x55, 0x87, 0x56, 0x2A, 0x01))
        assertEquals("volume_storage", vs.name)
        assertDec("19551.879", bd(vs))
        assertEquals("L", vs.unit)

        val vf = one(parseObj(0x49, 0xDC, 0x87))
        assertEquals("volume_flow_rate", vf.name)
        assertDec("34.780", bd(vf))
        assertEquals("m3/hr", vf.unit)
    }

    @Test
    fun accelerationSignedNegative() {
        val r = one(parseObj(0x63, 0x00, 0x57, 0xD0, 0xFF))
        assertEquals("acceleration_signed", r.name)
        assertDec("-3.123456", bd(r))
        assertEquals("m/s²", r.unit)
    }

    @Test
    fun speedSignedNegative() {
        val r = one(parseObj(0x62, 0x40, 0x99, 0xDF, 0xFF))
        assertEquals("speed_signed", r.name)
        assertDec("-2.123456", bd(r))
        assertEquals("m/s", r.unit)
    }

    @Test
    fun packetIdZeroAndMax() {
        val zero = parseObj(0x00, 0x00)
        assertTrue(zero.ok)
        assertEquals(0, zero.packetId)
        assertTrue(zero.measurements.isEmpty())

        val max = parseObj(0x00, 0xFF)
        assertTrue(max.ok)
        assertEquals(255, max.packetId)
    }

    @Test
    fun multipleDifferentSensorsKeepDistinctNames() {
        // 0x02 temperature + 0x03 humidity + 0x04 pressure 按 object id 升序
        val r = parseObj(0x02, 0xCA, 0x09, 0x03, 0xBF, 0x13, 0x04, 0x13, 0x8A, 0x01)
        assertTrue(r.ok)
        assertEquals(3, r.measurements.size)
        assertEquals("temperature", r.measurements[0].name)
        assertEquals("humidity", r.measurements[1].name)
        assertEquals("pressure", r.measurements[2].name)
    }

    @Test
    fun sameNameDifferentObjectIdsGetSuffix() {
        // 0x03 humidity(uint16) 与 0x2E humidity(uint8) 同名 → 第二个加 _2
        val r = parseObj(0x03, 0xBF, 0x13, 0x2E, 0x23)
        assertTrue(r.ok)
        assertEquals(2, r.measurements.size)
        assertEquals("humidity", r.measurements[0].name)
        assertEquals("humidity_2", r.measurements[1].name)
        assertDec("50.55", bd(r.measurements[0]))
        assertDec("35", bd(r.measurements[1]))
    }

    @Test
    fun sessionReplacesWholeSameNameGroup() {
        val twoTemps = BthomeCodec.parse(bytes(0x40, 0x02, 0xC4, 0x09, 0x02, 0xC4, 0x09))
        val onlyTemp = BthomeCodec.parse(bytes(0x40, 0x02, 0xCA, 0x09))
        val humidity = BthomeCodec.parse(bytes(0x40, 0x03, 0xBF, 0x13))

        val session = BtEnvSession()
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, twoTemps)
        session.accept("AA:BB:CC:DD:EE:01", null, -60, 200L, onlyTemp)
        val ms = parseJson(session.finish(8000))["devices"]!!.jsonArray[0]
            .jsonObject["measurements"]!!.jsonArray
        assertEquals(1, ms.size)
        assertEquals("temperature", ms[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("25.06", ms[0].jsonObject["value"]!!.jsonPrimitive.content)

        // 分组互不影响：只替换同名分组，humidity 新增时 temperature 保留
        val session2 = BtEnvSession()
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, twoTemps)
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 200L, onlyTemp)
        session2.accept("AA:BB:CC:DD:EE:01", null, -60, 300L, humidity)
        val ms2 = parseJson(session2.finish(8000))["devices"]!!.jsonArray[0]
            .jsonObject["measurements"]!!.jsonArray
        assertEquals(2, ms2.size)
        assertEquals("temperature", ms2[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("25.06", ms2[0].jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("humidity", ms2[1].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("50.55", ms2[1].jsonObject["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun sessionFinishRaisesScannedMsToMaxSeen() {
        val late = BtEnvSession()
        late.accept("AA:BB:CC:DD:EE:01", null, -60, 9000L, temp2506)
        val raised = parseJson(late.finish(1000))
        assertEquals(9000, raised["scannedMs"]!!.jsonPrimitive.int)

        val early = BtEnvSession()
        early.accept("AA:BB:CC:DD:EE:01", null, -60, 100L, temp2506)
        val kept = parseJson(early.finish(8000))
        assertEquals(8000, kept["scannedMs"]!!.jsonPrimitive.int)
    }

    @Test
    fun sessionConcurrentAcceptAndFinishInvariant() {
        val workers = 4
        repeat(50) { round ->
            val session = BtEnvSession()
            val start = CountDownLatch(1)
            // 每个工作线程先提交一条 ts=1000（> finish 传入的 500）的记录并报数，
            // 保证 finish 之前快照一定非空，避免「全部先关闭会话」导致空跑。
            val committed = CountDownLatch(workers)
            val errors = Collections.synchronizedList(ArrayList<Throwable>())
            val threads = (0 until workers).map { t ->
                Thread {
                    try {
                        start.await()
                        val mac = "AA:BB:CC:DD:EE:0${t + 1}"
                        session.accept(mac, null, -60, 1000L, temp2506)
                        committed.countDown()
                        // 后续 accept 与主线程的 finish 竞争（关闭后被忽略）
                        for (k in 2..200) {
                            session.accept(mac, null, -60, k * 500L, temp2506)
                        }
                    } catch (e: Throwable) {
                        errors.add(e)
                    }
                }
            }
            threads.forEach { it.start() }
            start.countDown()
            assertTrue("round $round workers did not commit in time", committed.await(10, TimeUnit.SECONDS))
            val json = session.finish(500)
            threads.forEach { it.join() }

            assertTrue("round $round errors: $errors", errors.isEmpty())
            val root = parseJson(json)
            val scannedMs = root["scannedMs"]!!.jsonPrimitive.int.toLong()
            val devices = root["devices"]!!.jsonArray
            assertTrue("round $round devices empty", devices.isNotEmpty())
            // 4 个 worker 都已在此之前完成首次 accept（committed 屏障），故设备数确定等于 workers
            assertEquals("round $round devices=${devices.size}", workers, devices.size)
            var maxLastSeen = 0L
            for (d in devices) {
                val lastSeen = d.jsonObject["lastSeenMs"]!!.jsonPrimitive.content.toLong()
                assertTrue("round $round lastSeen=$lastSeen scannedMs=$scannedMs", lastSeen <= scannedMs)
                if (lastSeen > maxLastSeen) maxLastSeen = lastSeen
            }
            assertTrue("round $round maxLastSeen=$maxLastSeen scannedMs=$scannedMs", scannedMs >= maxLastSeen)
            assertTrue("round $round scannedMs=$scannedMs should be raised to >=1000", scannedMs >= 1000L)

            // 关闭后再来的回调不得改变结果
            session.accept("AA:BB:CC:DD:EE:99", null, -50, 200_000L, temp2506)
            session.noteHandlerError()
            val again = parseJson(session.finish(1))
            assertEquals(devices.size, again["devices"]!!.jsonArray.size)
            assertEquals(scannedMs, again["scannedMs"]!!.jsonPrimitive.int.toLong())
            assertNull(again["handlerErrors"])
        }
    }

    @Test
    fun sessionUnknownMacOnlyCountsEnvDeviceNotDevicesSeen() {
        val session = BtEnvSession()
        session.accept(null, null, -60, 100L, temp2506)
        val root = parseJson(session.finish(8000))
        assertEquals(0, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, root["envDeviceCount"]!!.jsonPrimitive.int)
        val d = root["devices"]!!.jsonArray[0].jsonObject
        assertEquals("unknown", d["mac"]!!.jsonPrimitive.content)
        assertEquals(0, d["parseErrors"]!!.jsonPrimitive.int)
    }
}
