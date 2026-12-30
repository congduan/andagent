package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbTempSensorRulesTest {

    private fun s(v: String): JsonElement = JsonPrimitive(v)
    private fun n(v: Int): JsonElement = JsonPrimitive(v)
    private fun d(v: Double): JsonElement = JsonPrimitive(v)
    private fun b(v: Boolean): JsonElement = JsonPrimitive(v)
    private fun arr(): JsonElement = JsonArray(emptyList())
    private fun obj(): JsonElement = JsonObject(emptyMap())

    private fun parse(
        action: JsonElement? = null,
        deviceId: JsonElement? = null,
        vidPid: JsonElement? = null,
        iface: JsonElement? = null,
        timeout: JsonElement? = null,
    ): UsbEnvArgs = UsbTempSensorRules.parseArgs(action, deviceId, vidPid, iface, timeout)

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    private val ACTION_TYPE_ERR = "ERROR: action 需为字符串 list|read"
    private val ACTION_VALUE_ERR = "ERROR: action 仅支持 list|read"
    private val VID_PID_ERR = "ERROR: vid_pid 需为 xxxx:yyyy 的十六进制 VID:PID（4 位十六进制，如 0c45:7402）"
    private val MUTEX_ERR = "ERROR: device_id 与 vid_pid 只能提供一个，请二选一"
    private val LIST_ONLY_ERR = "ERROR: device_id/vid_pid/interface/timeout_ms 仅支持 action=read"

    /* --------------------------- parseArgs ---------------------------- */

    @Test
    fun parseArgsDefaultsToListWithTimeout2000() {
        val a = parse()
        assertEquals("list", a.action)
        assertNull(a.deviceId)
        assertNull(a.vidPid)
        assertNull(a.interfaceIndex)
        assertEquals(2000, a.timeoutMs)
        assertNull(a.error)
    }

    @Test
    fun parseArgsExplicitNullsAreNotProvided() {
        val a = parse(JsonNull, JsonNull, JsonNull, JsonNull, JsonNull)
        assertEquals("list", a.action)
        assertNull(a.deviceId)
        assertNull(a.vidPid)
        assertNull(a.interfaceIndex)
        assertEquals(2000, a.timeoutMs)
        assertNull(a.error)
    }

    @Test
    fun parseArgsActionReadTrimsAndLowercases() {
        val a = parse(action = s("  ReAd "))
        assertEquals("read", a.action)
        assertNull(a.error)
    }

    @Test
    fun parseArgsActionListTrimsAndLowercases() {
        val a = parse(action = s(" LIST "))
        assertEquals("list", a.action)
        assertNull(a.error)
    }

    @Test
    fun parseArgsActionEmptyStringIsInvalidValue() {
        assertEquals(ACTION_VALUE_ERR, parse(action = s("")).error)
    }

    @Test
    fun parseArgsActionUnknownStringIsInvalidValue() {
        assertEquals(ACTION_VALUE_ERR, parse(action = s("status")).error)
    }

    @Test
    fun parseArgsActionIntIsTypeError() {
        assertEquals(ACTION_TYPE_ERR, parse(action = n(1)).error)
    }

    @Test
    fun parseArgsActionDoubleIsTypeError() {
        assertEquals(ACTION_TYPE_ERR, parse(action = d(1.5)).error)
    }

    @Test
    fun parseArgsActionBooleanIsTypeError() {
        assertEquals(ACTION_TYPE_ERR, parse(action = b(true)).error)
    }

    @Test
    fun parseArgsActionArrayIsTypeError() {
        assertEquals(ACTION_TYPE_ERR, parse(action = arr()).error)
    }

    @Test
    fun parseArgsActionObjectIsTypeError() {
        assertEquals(ACTION_TYPE_ERR, parse(action = obj()).error)
    }

    @Test
    fun parseArgsDeviceIdPositiveAccepted() {
        val a = parse(action = s("read"), deviceId = n(7))
        assertEquals(7, a.deviceId)
        assertNull(a.error)
    }

    @Test
    fun parseArgsDeviceIdZeroRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = n(0)).error)
    }

    @Test
    fun parseArgsDeviceIdNegativeRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = n(-1)).error)
    }

    @Test
    fun parseArgsDeviceIdStringRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = s("7")).error)
    }

    @Test
    fun parseArgsDeviceIdDecimalLiteralRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = d(3.0)).error)
    }

    @Test
    fun parseArgsDeviceIdBooleanRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = b(true)).error)
    }

    @Test
    fun parseArgsDeviceIdArrayRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = arr()).error)
    }

    @Test
    fun parseArgsDeviceIdObjectRejected() {
        assertEquals("ERROR: device_id 需为正整数", parse(action = s("read"), deviceId = obj()).error)
    }

    @Test
    fun parseArgsDeviceIdJsonNullTreatedAsMissing() {
        val a = parse(action = s("read"), deviceId = JsonNull)
        assertNull(a.deviceId)
        assertNull(a.error)
    }

    @Test
    fun parseArgsVidPidLowercaseAccepted() {
        val a = parse(action = s("read"), vidPid = s("0c45:7402"))
        assertEquals("0c45:7402", a.vidPid)
        assertNull(a.error)
    }

    @Test
    fun parseArgsVidPidUppercaseNormalized() {
        val a = parse(action = s("read"), vidPid = s("0C45:7402"))
        assertEquals("0c45:7402", a.vidPid)
        assertNull(a.error)
    }

    @Test
    fun parseArgsVidPidMixedCaseNormalized() {
        val a = parse(action = s("read"), vidPid = s("413D:2107"))
        assertEquals("413d:2107", a.vidPid)
        assertNull(a.error)
    }

    @Test
    fun parseArgsVidPidMissingLeadingZeroRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = s("c45:7402")).error)
    }

    @Test
    fun parseArgsVidPidWrongLengthRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = s("0c45:740")).error)
    }

    @Test
    fun parseArgsVidPidNonHexRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = s("0c45:zzzz")).error)
    }

    @Test
    fun parseArgsVidPidWrongSeparatorRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = s("0c45-7402")).error)
    }

    @Test
    fun parseArgsVidPidWhitespaceRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = s(" 0c45:7402 ")).error)
    }

    @Test
    fun parseArgsVidPidNumberRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = n(1)).error)
    }

    @Test
    fun parseArgsVidPidBooleanRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = b(false)).error)
    }

    @Test
    fun parseArgsVidPidArrayRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = arr()).error)
    }

    @Test
    fun parseArgsVidPidObjectRejected() {
        assertEquals(VID_PID_ERR, parse(action = s("read"), vidPid = obj()).error)
    }

    @Test
    fun parseArgsVidPidJsonNullTreatedAsMissing() {
        val a = parse(action = s("read"), vidPid = JsonNull)
        assertNull(a.vidPid)
        assertNull(a.error)
    }

    @Test
    fun parseArgsDeviceIdAndVidPidMutuallyExclusive() {
        val a = parse(action = s("read"), deviceId = n(1), vidPid = s("0c45:7402"))
        assertEquals(MUTEX_ERR, a.error)
    }

    @Test
    fun parseArgsInterfaceZeroAccepted() {
        val a = parse(action = s("read"), iface = n(0))
        assertEquals(0, a.interfaceIndex)
        assertNull(a.error)
    }

    @Test
    fun parseArgsInterfacePositiveAccepted() {
        val a = parse(action = s("read"), iface = n(3))
        assertEquals(3, a.interfaceIndex)
        assertNull(a.error)
    }

    @Test
    fun parseArgsInterfaceNegativeRejected() {
        assertEquals("ERROR: interface 需为非负整数", parse(action = s("read"), iface = n(-1)).error)
    }

    @Test
    fun parseArgsInterfaceStringRejected() {
        assertEquals("ERROR: interface 需为非负整数", parse(action = s("read"), iface = s("0")).error)
    }

    @Test
    fun parseArgsInterfaceDecimalRejected() {
        assertEquals("ERROR: interface 需为非负整数", parse(action = s("read"), iface = d(1.0)).error)
    }

    @Test
    fun parseArgsInterfaceBooleanRejected() {
        assertEquals("ERROR: interface 需为非负整数", parse(action = s("read"), iface = b(true)).error)
    }

    @Test
    fun parseArgsInterfaceArrayRejected() {
        assertEquals("ERROR: interface 需为非负整数", parse(action = s("read"), iface = arr()).error)
    }

    @Test
    fun parseArgsInterfaceJsonNullTreatedAsMissing() {
        val a = parse(action = s("read"), iface = JsonNull)
        assertNull(a.interfaceIndex)
        assertNull(a.error)
    }

    @Test
    fun parseArgsTimeoutLowerBound200Accepted() {
        val a = parse(action = s("read"), timeout = n(200))
        assertEquals(200, a.timeoutMs)
        assertNull(a.error)
    }

    @Test
    fun parseArgsTimeoutUpperBound10000Accepted() {
        val a = parse(action = s("read"), timeout = n(10000))
        assertEquals(10000, a.timeoutMs)
        assertNull(a.error)
    }

    @Test
    fun parseArgsTimeout199Rejected() {
        assertEquals("ERROR: timeout_ms 需为 200-10000 的整数", parse(action = s("read"), timeout = n(199)).error)
    }

    @Test
    fun parseArgsTimeout10001Rejected() {
        assertEquals("ERROR: timeout_ms 需为 200-10000 的整数", parse(action = s("read"), timeout = n(10001)).error)
    }

    @Test
    fun parseArgsTimeoutDecimalRejected() {
        assertEquals("ERROR: timeout_ms 需为 200-10000 的整数", parse(action = s("read"), timeout = d(2000.0)).error)
    }

    @Test
    fun parseArgsTimeoutStringRejected() {
        assertEquals("ERROR: timeout_ms 需为 200-10000 的整数", parse(action = s("read"), timeout = s("2000")).error)
    }

    @Test
    fun parseArgsTimeoutBooleanRejected() {
        assertEquals("ERROR: timeout_ms 需为 200-10000 的整数", parse(action = s("read"), timeout = b(true)).error)
    }

    @Test
    fun parseArgsTimeoutArrayRejected() {
        assertEquals("ERROR: timeout_ms 需为 200-10000 的整数", parse(action = s("read"), timeout = arr()).error)
    }

    @Test
    fun parseArgsTimeoutJsonNullUsesDefault() {
        val a = parse(action = s("read"), timeout = JsonNull)
        assertEquals(2000, a.timeoutMs)
        assertNull(a.error)
    }

    @Test
    fun parseArgsListWithDeviceIdRejected() {
        assertEquals(LIST_ONLY_ERR, parse(action = s("list"), deviceId = n(1)).error)
    }

    @Test
    fun parseArgsListWithVidPidRejected() {
        assertEquals(LIST_ONLY_ERR, parse(action = s("list"), vidPid = s("0c45:7402")).error)
    }

    @Test
    fun parseArgsListWithInterfaceRejected() {
        assertEquals(LIST_ONLY_ERR, parse(action = s("list"), iface = n(0)).error)
    }

    @Test
    fun parseArgsListWithTimeoutRejected() {
        assertEquals(LIST_ONLY_ERR, parse(action = s("list"), timeout = n(2000)).error)
    }

    @Test
    fun parseArgsListWithAllNullsAccepted() {
        val a = parse(action = s("list"), deviceId = JsonNull, vidPid = JsonNull, iface = JsonNull, timeout = JsonNull)
        assertNull(a.error)
        assertEquals("list", a.action)
    }

    @Test
    fun parseArgsListWithOneNullAndOneExplicitRejected() {
        val a = parse(action = s("list"), deviceId = JsonNull, timeout = n(2000))
        assertEquals(LIST_ONLY_ERR, a.error)
    }

    @Test
    fun parseArgsOmittedActionWithReadParamRejected() {
        val a = parse(timeout = n(2000))
        assertEquals(LIST_ONLY_ERR, a.error)
    }

    @Test
    fun parseArgsReadWithoutParamsAccepted() {
        val a = parse(action = s("read"))
        assertEquals("read", a.action)
        assertNull(a.deviceId)
        assertNull(a.vidPid)
        assertNull(a.interfaceIndex)
        assertEquals(2000, a.timeoutMs)
        assertNull(a.error)
    }

    @Test
    fun parseArgsReadWithAllParamsAccepted() {
        val a = parse(action = s("read"), deviceId = n(5), iface = n(1), timeout = n(500))
        assertEquals("read", a.action)
        assertEquals(5, a.deviceId)
        assertEquals(1, a.interfaceIndex)
        assertEquals(500, a.timeoutMs)
        assertNull(a.error)
    }

    /* ------------------------------ ids -------------------------------- */

    @Test
    fun familyOfHid0c457401() {
        assertEquals("temper_hid", UsbTempSensorRules.familyOf(0x0c45, 0x7401))
    }

    @Test
    fun familyOfHid0c457402() {
        assertEquals("temper_hid", UsbTempSensorRules.familyOf(0x0c45, 0x7402))
    }

    @Test
    fun familyOfHid413d2107() {
        assertEquals("temper_hid", UsbTempSensorRules.familyOf(0x413d, 0x2107))
    }

    @Test
    fun familyOfSerial1a865523() {
        assertEquals("temper_serial", UsbTempSensorRules.familyOf(0x1a86, 0x5523))
    }

    @Test
    fun familyOfSerial1a86e025() {
        assertEquals("temper_serial", UsbTempSensorRules.familyOf(0x1a86, 0xe025))
    }

    @Test
    fun familyOfUnknownReturnsNull() {
        assertNull(UsbTempSensorRules.familyOf(0x1234, 0x5678))
    }

    @Test
    fun familyOfUnknownPidReturnsNull() {
        assertNull(UsbTempSensorRules.familyOf(0x0c45, 0x9999))
    }

    @Test
    fun normalizeVidPidLowercasePadded() {
        assertEquals("0c45:7402", UsbTempSensorRules.normalizeVidPid(0x0c45, 0x7402))
    }

    @Test
    fun normalizeVidPidZeroPads() {
        assertEquals("0001:0002", UsbTempSensorRules.normalizeVidPid(1, 2))
    }

    @Test
    fun parseVidPidLowercase() {
        assertEquals(0x0c45 to 0x7402, UsbTempSensorRules.parseVidPid("0c45:7402"))
    }

    @Test
    fun parseVidPidUppercase() {
        assertEquals(0x0c45 to 0x7402, UsbTempSensorRules.parseVidPid("0C45:7402"))
    }

    @Test
    fun parseVidPidMixedCase() {
        assertEquals(0x413d to 0x2107, UsbTempSensorRules.parseVidPid("413D:2107"))
    }

    @Test
    fun parseVidPidRejectsMissingLeadingZero() {
        assertNull(UsbTempSensorRules.parseVidPid("c45:7402"))
    }

    @Test
    fun parseVidPidRejectsWrongLength() {
        assertNull(UsbTempSensorRules.parseVidPid("0c45:74022"))
    }

    @Test
    fun parseVidPidRejectsNonHex() {
        assertNull(UsbTempSensorRules.parseVidPid("0c45:74zz"))
    }

    @Test
    fun parseVidPidRejectsMissingColon() {
        assertNull(UsbTempSensorRules.parseVidPid("0c457402"))
    }

    @Test
    fun parseVidPidRejectsWhitespace() {
        assertNull(UsbTempSensorRules.parseVidPid("0c45:7402 "))
    }

    @Test
    fun parseVidPidRejects0xPrefix() {
        assertNull(UsbTempSensorRules.parseVidPid("0x45:7402"))
    }

    /* -------------------------- firmwareProfile ------------------------ */

    @Test
    fun profileTemperF12() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerF1.2")!!
        assertEquals("TEMPerF1.2", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(256.0, p.internalTemperatureDivisor, 0.0)
        assertNull(p.internalHumidityOffset)
        assertNull(p.externalTemperatureOffset)
        assertNull(p.externalHumidityOffset)
        assertFalse(p.sht20)
    }

    @Test
    fun profileTemperF14() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerF1.4")!!
        assertEquals("TEMPerF1.4", p.label)
        assertEquals(256.0, p.internalTemperatureDivisor, 0.0)
    }

    @Test
    fun profileTemper1F1PrefixTenChars() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer1F1.5F")!!
        assertEquals("TEMPer1F1.", p.label)
        assertEquals(256.0, p.internalTemperatureDivisor, 0.0)
        assertFalse(p.sht20)
    }

    @Test
    fun profileTemperGold31() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerGold_V3.1")!!
        assertEquals("TEMPerGold_V3.1", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(100.0, p.internalTemperatureDivisor, 0.0)
        assertNull(p.internalHumidityOffset)
        assertNull(p.externalTemperatureOffset)
        assertFalse(p.sht20)
    }

    @Test
    fun profileTemperGold33() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerGold_V3.3")!!
        assertEquals("TEMPerGold_V3.3", p.label)
    }

    @Test
    fun profileTemperGold34() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerGold_V3.4")!!
        assertEquals("TEMPerGold_V3.4", p.label)
    }

    @Test
    fun profileTemperX31() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerX_V3.1")!!
        assertEquals("TEMPerX_V3.1", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(100.0, p.internalTemperatureDivisor, 0.0)
        assertEquals(4, p.internalHumidityOffset)
        assertEquals(100.0, p.internalHumidityDivisor!!, 0.0)
        assertEquals(10, p.externalTemperatureOffset)
        assertEquals(100.0, p.externalTemperatureDivisor!!, 0.0)
        assertEquals(12, p.externalHumidityOffset)
        assertEquals(100.0, p.externalHumidityDivisor!!, 0.0)
        assertFalse(p.sht20)
    }

    @Test
    fun profileTemperX33() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerX_V3.3")!!
        assertEquals("TEMPerX_V3.3", p.label)
    }

    @Test
    fun profileTemper2M12V13() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer2_M12_V1.3")!!
        assertEquals("TEMPer2_M12_V1.3", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(256.0, p.internalTemperatureDivisor, 0.0)
        assertNull(p.internalHumidityOffset)
        assertEquals(4, p.externalTemperatureOffset)
        assertEquals(256.0, p.externalTemperatureDivisor!!, 0.0)
        assertNull(p.externalHumidityOffset)
    }

    @Test
    fun profileTemper2V37() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer2_V3.7")!!
        assertEquals("TEMPer2_V3.7", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(100.0, p.internalTemperatureDivisor, 0.0)
        assertEquals(10, p.externalTemperatureOffset)
        assertEquals(100.0, p.externalTemperatureDivisor!!, 0.0)
        assertNull(p.internalHumidityOffset)
        assertNull(p.externalHumidityOffset)
    }

    @Test
    fun profileTemper2V39() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer2_V3.9")!!
        assertEquals("TEMPer2_V3.9", p.label)
    }

    @Test
    fun profileTemperHumV39() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerHUM_V3.9")!!
        assertEquals("TEMPerHUM_V3.9", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(100.0, p.internalTemperatureDivisor, 0.0)
        assertEquals(4, p.internalHumidityOffset)
        assertEquals(100.0, p.internalHumidityDivisor!!, 0.0)
        assertEquals(10, p.externalTemperatureOffset)
        assertEquals(100.0, p.externalTemperatureDivisor!!, 0.0)
        assertNull(p.externalHumidityOffset)
        assertNull(p.externalHumidityDivisor)
        assertFalse(p.sht20)
    }

    @Test
    fun profileTemper1FH1V15F() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer1F_H1V1.5F")!!
        assertEquals("TEMPer1F_H1V1.5F", p.label)
        assertEquals(2, p.internalTemperatureOffset)
        assertEquals(1.0, p.internalTemperatureDivisor, 0.0)
        assertEquals(4, p.internalHumidityOffset)
        assertEquals(1.0, p.internalHumidityDivisor!!, 0.0)
        assertNull(p.externalTemperatureOffset)
        assertNull(p.externalHumidityOffset)
        assertTrue(p.sht20)
    }

    @Test
    fun profileUnknownEmptyReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile(""))
    }

    @Test
    fun profileUnknownSimilarVersionReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile("TEMPerF1.3"))
    }

    @Test
    fun profileUnknownGoldVersionReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile("TEMPerGold_V3.2"))
    }

    @Test
    fun profileUnknownXVersionReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile("TEMPerX_V3.2"))
    }

    @Test
    fun profileUnknownTemper2VersionReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile("TEMPer2_V3.8"))
    }

    @Test
    fun profileUnknownHumVersionReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile("TEMPerHUM_V3.8"))
    }

    @Test
    fun profileUnknownSht20VersionReturnsNull() {
        assertNull(UsbTempSensorRules.firmwareProfile("TEMPer1F_H1V1.4F"))
    }

    @Test
    fun profileLowercaseDoesNotMatch() {
        assertNull(UsbTempSensorRules.firmwareProfile("temperf1.2"))
    }

    @Test
    fun profileExtendedTemperF12TruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerF1.2EXTRA")!!
        assertEquals("TEMPerF1.2", p.label)
    }

    @Test
    fun profileExtendedTemperGoldTruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerGold_V3.1EXTRA")!!
        assertEquals("TEMPerGold_V3.1", p.label)
    }

    @Test
    fun profileExtendedTemperXTruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerX_V3.1EXTRA")!!
        assertEquals("TEMPerX_V3.1", p.label)
    }

    @Test
    fun profileExtendedTemper2M12TruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer2_M12_V1.3EXTRA")!!
        assertEquals("TEMPer2_M12_V1.3", p.label)
    }

    @Test
    fun profileExtendedTemper2V37TruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer2_V3.7EXTRA")!!
        assertEquals("TEMPer2_V3.7", p.label)
    }

    @Test
    fun profileExtendedTemperHumTruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPerHUM_V3.9EXTRA")!!
        assertEquals("TEMPerHUM_V3.9", p.label)
    }

    @Test
    fun profileExtendedSht20TruncatesLabel() {
        val p = UsbTempSensorRules.firmwareProfile("TEMPer1F_H1V1.5FEXTRA")!!
        assertEquals("TEMPer1F_H1V1.5F", p.label)
        assertTrue(p.sht20)
    }

    /* ------------------------------ parseAt ---------------------------- */

    @Test
    fun parseAtPositiveBigEndianDiv100() {
        val v = UsbTempSensorRules.parseAt(bytes(0x09, 0x8B), 0, 100.0)!!
        assertEquals(24.43, v, 1e-9)
    }

    @Test
    fun parseAtNegativeBigEndianDiv100() {
        val v = UsbTempSensorRules.parseAt(bytes(0xFF, 0xF6), 0, 100.0)!!
        assertEquals(-0.10, v, 1e-9)
    }

    @Test
    fun parseAtPositiveDiv256() {
        val v = UsbTempSensorRules.parseAt(bytes(0x0C, 0x00), 0, 256.0)!!
        assertEquals(12.0, v, 1e-9)
    }

    @Test
    fun parseAtNegativeDiv256() {
        val v = UsbTempSensorRules.parseAt(bytes(0xFE, 0x00), 0, 256.0)!!
        assertEquals(-2.0, v, 1e-9)
    }

    @Test
    fun parseAtSentinelReturnsNull() {
        assertNull(UsbTempSensorRules.parseAt(bytes(0x4E, 0x20), 0, 100.0))
    }

    @Test
    fun parseAtSentinelLikeValueNotRejected() {
        val v = UsbTempSensorRules.parseAt(bytes(0x4E, 0x21), 0, 100.0)!!
        assertEquals(200.01, v, 1e-9)
    }

    @Test
    fun parseAtNonZeroOffset() {
        val v = UsbTempSensorRules.parseAt(bytes(0, 0, 0x09, 0x8B), 2, 100.0)!!
        assertEquals(24.43, v, 1e-9)
    }

    @Test
    fun parseAtEmptyDataReturnsNull() {
        assertNull(UsbTempSensorRules.parseAt(bytes(), 0, 100.0))
    }

    @Test
    fun parseAtSingleByteDataReturnsNull() {
        assertNull(UsbTempSensorRules.parseAt(bytes(0x09), 0, 100.0))
    }

    @Test
    fun parseAtOffsetAtLastByteReturnsNull() {
        assertNull(UsbTempSensorRules.parseAt(bytes(0x09, 0x8B), 1, 100.0))
    }

    @Test
    fun parseAtNegativeOffsetReturnsNull() {
        assertNull(UsbTempSensorRules.parseAt(bytes(0x09, 0x8B), -1, 100.0))
    }

    @Test
    fun parseAtDivisorOneReturnsRawSignedPositive() {
        val v = UsbTempSensorRules.parseAt(bytes(0x20, 0x00), 0, 1.0)!!
        assertEquals(8192.0, v, 0.0)
    }

    @Test
    fun parseAtDivisorOneReturnsRawSignedNegative() {
        val v = UsbTempSensorRules.parseAt(bytes(0xFC, 0x18), 0, 1.0)!!
        assertEquals(-1000.0, v, 0.0)
    }

    @Test
    fun parseAtZeroValueReturnsZero() {
        val v = UsbTempSensorRules.parseAt(bytes(0x00, 0x00), 0, 100.0)!!
        assertEquals(0.0, v, 0.0)
    }

    /* ---------------------------- parseReading -------------------------- */

    @Test
    fun parseReadingTemperF12OnlyInternalTemperature() {
        val r = UsbTempSensorRules.parseReading("TEMPerF1.2", bytes(0, 0, 0x0C, 0x00, 0, 0, 0, 0))
        assertTrue(r.recognized)
        assertEquals("TEMPerF1.2", r.profileLabel)
        assertEquals(12.0, r.internalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
        assertNull(r.externalTemperatureC)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingTemper1F1FamilyUsesInternalOnly() {
        val r = UsbTempSensorRules.parseReading("TEMPer1F1.5F", bytes(0, 0, 0x10, 0x00, 0, 0, 0, 0))
        assertTrue(r.recognized)
        assertEquals("TEMPer1F1.", r.profileLabel)
        assertEquals(16.0, r.internalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
    }

    @Test
    fun parseReadingTemperGoldInternalTemperature() {
        val r = UsbTempSensorRules.parseReading("TEMPerGold_V3.1", bytes(0, 0, 0x09, 0x8B, 0, 0, 0, 0))
        assertTrue(r.recognized)
        assertEquals("TEMPerGold_V3.1", r.profileLabel)
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
        assertNull(r.externalTemperatureC)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingTemperGoldNegativeTemperature() {
        val r = UsbTempSensorRules.parseReading("TEMPerGold_V3.3", bytes(0, 0, 0xFF, 0xF6, 0, 0, 0, 0))
        assertEquals(-0.10, r.internalTemperatureC!!, 1e-9)
    }

    @Test
    fun parseReadingTemperXAllFourFields() {
        val data = bytes(
            0, 0,
            0x09, 0x8B,
            0x14, 0x52,
            0, 0, 0, 0,
            0x09, 0x7C,
            0x15, 0x2C,
            0, 0,
        )
        val r = UsbTempSensorRules.parseReading("TEMPerX_V3.1", data)
        assertTrue(r.recognized)
        assertEquals("TEMPerX_V3.1", r.profileLabel)
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
        assertEquals(52.02, r.internalHumidityPct!!, 1e-9)
        assertEquals(24.28, r.externalTemperatureC!!, 1e-9)
        assertEquals(54.20, r.externalHumidityPct!!, 1e-9)
    }

    @Test
    fun parseReadingTemperXSentinelFieldNull() {
        val data = bytes(
            0, 0,
            0x09, 0x8B,
            0x4E, 0x20,
            0, 0, 0, 0,
            0x09, 0x7C,
            0x15, 0x2C,
            0, 0,
        )
        val r = UsbTempSensorRules.parseReading("TEMPerX_V3.3", data)
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
        assertEquals(24.28, r.externalTemperatureC!!, 1e-9)
        assertEquals(54.20, r.externalHumidityPct!!, 1e-9)
    }

    @Test
    fun parseReadingTemperXShortDataNulls() {
        val r = UsbTempSensorRules.parseReading("TEMPerX_V3.1", bytes(0, 0, 0x09, 0x8B))
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
        assertNull(r.externalTemperatureC)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingTemper2M12TwoTemperatures() {
        val data = bytes(0, 0, 0x0C, 0x00, 0x10, 0x00, 0, 0)
        val r = UsbTempSensorRules.parseReading("TEMPer2_M12_V1.3", data)
        assertTrue(r.recognized)
        assertEquals("TEMPer2_M12_V1.3", r.profileLabel)
        assertEquals(12.0, r.internalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
        assertEquals(16.0, r.externalTemperatureC!!, 1e-9)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingTemper2V37TwoTemperatures() {
        val data = bytes(0, 0, 0x09, 0x8B, 0, 0, 0, 0, 0, 0, 0x09, 0x7C)
        val r = UsbTempSensorRules.parseReading("TEMPer2_V3.7", data)
        assertEquals("TEMPer2_V3.7", r.profileLabel)
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
        assertEquals(24.28, r.externalTemperatureC!!, 1e-9)
        assertNull(r.internalHumidityPct)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingTemper2V39Label() {
        val data = bytes(0, 0, 0x09, 0x8B, 0, 0, 0, 0, 0, 0, 0x09, 0x7C)
        val r = UsbTempSensorRules.parseReading("TEMPer2_V3.9", data)
        assertEquals("TEMPer2_V3.9", r.profileLabel)
        assertTrue(r.recognized)
    }

    @Test
    fun parseReadingTemperHumFieldsWithoutExternalHumidity() {
        val data = bytes(
            0, 0,
            0x09, 0x8B,
            0x14, 0x52,
            0, 0, 0, 0,
            0x09, 0x7C,
            0x15, 0x2C,
            0, 0,
        )
        val r = UsbTempSensorRules.parseReading("TEMPerHUM_V3.9", data)
        assertTrue(r.recognized)
        assertEquals("TEMPerHUM_V3.9", r.profileLabel)
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
        assertEquals(52.02, r.internalHumidityPct!!, 1e-9)
        assertEquals(24.28, r.externalTemperatureC!!, 1e-9)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingTemperHumSentinelNulls() {
        val data = bytes(0, 0, 0x4E, 0x20, 0x14, 0x52, 0, 0, 0, 0, 0x4E, 0x20)
        val r = UsbTempSensorRules.parseReading("TEMPerHUM_V3.9", data)
        assertNull(r.internalTemperatureC)
        assertEquals(52.02, r.internalHumidityPct!!, 1e-9)
        assertNull(r.externalTemperatureC)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingSht20Formula() {
        val data = bytes(0, 0, 0x20, 0x00, 0x08, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val r = UsbTempSensorRules.parseReading("TEMPer1F_H1V1.5F", data)
        assertTrue(r.recognized)
        assertEquals("TEMPer1F_H1V1.5F", r.profileLabel)
        assertEquals(41.01, r.internalTemperatureC!!, 1e-9)
        assertEquals(56.5, r.internalHumidityPct!!, 1e-9)
        assertNull(r.externalTemperatureC)
        assertNull(r.externalHumidityPct)
    }

    @Test
    fun parseReadingSht20Zeros() {
        val data = bytes(0, 0, 0x00, 0x00, 0x00, 0x00, 0, 0)
        val r = UsbTempSensorRules.parseReading("TEMPer1F_H1V1.5F", data)
        assertEquals(-46.85, r.internalTemperatureC!!, 1e-9)
        assertEquals(-6.0, r.internalHumidityPct!!, 1e-9)
    }

    @Test
    fun parseReadingSht20SentinelTemperatureNullHumidityKept() {
        val data = bytes(0, 0, 0x4E, 0x20, 0x08, 0x00, 0, 0)
        val r = UsbTempSensorRules.parseReading("TEMPer1F_H1V1.5F", data)
        assertNull(r.internalTemperatureC)
        assertEquals(56.5, r.internalHumidityPct!!, 1e-9)
    }

    @Test
    fun parseReadingSht20EmptyDataNulls() {
        val r = UsbTempSensorRules.parseReading("TEMPer1F_H1V1.5F", bytes())
        assertTrue(r.recognized)
        assertNull(r.internalTemperatureC)
        assertNull(r.internalHumidityPct)
    }

    @Test
    fun parseReadingUnknownFirmwareAllNull() {
        val r = UsbTempSensorRules.parseReading("UNKNOWN_FW", bytes(0, 0, 0x09, 0x8B, 0, 0, 0, 0))
        assertFalse(r.recognized)
        assertNull(r.profileLabel)
        assertNull(r.internalTemperatureC)
        assertNull(r.internalHumidityPct)
        assertNull(r.externalTemperatureC)
        assertNull(r.externalHumidityPct)
        assertEquals("UNKNOWN_FW", r.firmware)
    }

    @Test
    fun parseReadingEmptyFirmwareAllNull() {
        val r = UsbTempSensorRules.parseReading("", bytes(0, 0, 0x09, 0x8B))
        assertFalse(r.recognized)
        assertNull(r.profileLabel)
        assertNull(r.internalTemperatureC)
    }

    @Test
    fun parseReadingTemperGoldEmptyDataInternalNull() {
        val r = UsbTempSensorRules.parseReading("TEMPerGold_V3.1", bytes())
        assertTrue(r.recognized)
        assertNull(r.internalTemperatureC)
    }

    @Test
    fun parseReadingTemperGoldShortDataInternalNull() {
        val r = UsbTempSensorRules.parseReading("TEMPerGold_V3.1", bytes(0, 0, 0x09))
        assertNull(r.internalTemperatureC)
    }

    @Test
    fun parseReadingExtendedFirmwareProfileLabelTruncated() {
        val data = bytes(0, 0, 0x09, 0x8B, 0, 0, 0, 0)
        val r = UsbTempSensorRules.parseReading("TEMPerGold_V3.1EXTRA", data)
        assertTrue(r.recognized)
        assertEquals("TEMPerGold_V3.1", r.profileLabel)
        assertEquals(24.43, r.internalTemperatureC!!, 1e-9)
    }

    @Test
    fun parseReadingEchoesFirmwareString() {
        val r = UsbTempSensorRules.parseReading("TEMPerGold_V3.1", bytes(0, 0, 0x09, 0x8B))
        assertEquals("TEMPerGold_V3.1", r.firmware)
    }

    /* --------------------------- sanitizeFirmware ----------------------- */

    @Test
    fun sanitizeFirmwareNormalString() {
        val raw = "TEMPerGold_V3.1".toByteArray(Charsets.US_ASCII)
        assertEquals("TEMPerGold_V3.1", UsbTempSensorRules.sanitizeFirmware(raw))
    }

    @Test
    fun sanitizeFirmwareFiltersControlCharacters() {
        val raw = bytes('T'.code, 0x00, 'E'.code, 0x01, 0x0A, 0x7F, 'M'.code)
        assertEquals("TEM", UsbTempSensorRules.sanitizeFirmware(raw))
    }

    @Test
    fun sanitizeFirmwareFiltersHighBytes() {
        val raw = bytes('T'.code, 0x80, 'E'.code, 0xFF, 'M'.code)
        assertEquals("TEM", UsbTempSensorRules.sanitizeFirmware(raw))
    }

    @Test
    fun sanitizeFirmwareTrimsLeadingAndTrailingWhitespace() {
        val raw = "  TEMPer  ".toByteArray(Charsets.US_ASCII)
        assertEquals("TEMPer", UsbTempSensorRules.sanitizeFirmware(raw))
    }

    @Test
    fun sanitizeFirmwareKeepsInternalSpaces() {
        val raw = " TEMPer Gold ".toByteArray(Charsets.US_ASCII)
        assertEquals("TEMPer Gold", UsbTempSensorRules.sanitizeFirmware(raw))
    }

    @Test
    fun sanitizeFirmwareTruncatesTo64Chars() {
        val raw = "A".repeat(70).toByteArray(Charsets.US_ASCII)
        val out = UsbTempSensorRules.sanitizeFirmware(raw)
        assertEquals(64, out.length)
        assertEquals("A".repeat(64), out)
    }

    @Test
    fun sanitizeFirmwareKeepsExactly64Chars() {
        val raw = "B".repeat(64).toByteArray(Charsets.US_ASCII)
        assertEquals("B".repeat(64), UsbTempSensorRules.sanitizeFirmware(raw))
    }

    @Test
    fun sanitizeFirmwareEmptyBytes() {
        assertEquals("", UsbTempSensorRules.sanitizeFirmware(bytes()))
    }

    @Test
    fun sanitizeFirmwareAllNonPrintable() {
        assertEquals("", UsbTempSensorRules.sanitizeFirmware(bytes(0x00, 0x01, 0x7F, 0x80, 0xFF)))
    }

    /* ------------------------------ helpers ----------------------------- */

    @Test
    fun hexOfEmpty() {
        assertEquals("", UsbTempSensorRules.hexOf(bytes()))
    }

    @Test
    fun hexOfLowercaseNoSeparator() {
        assertEquals("0186ff", UsbTempSensorRules.hexOf(bytes(0x01, 0x86, 0xFF)))
    }

    @Test
    fun hexOfZeroByte() {
        assertEquals("00", UsbTempSensorRules.hexOf(bytes(0x00)))
    }

    @Test
    fun hexOfHighBytes() {
        assertEquals("80e025", UsbTempSensorRules.hexOf(bytes(0x80, 0xE0, 0x25)))
    }

    @Test
    fun round2Positive() {
        assertEquals(24.43, UsbTempSensorRules.round2(24.434), 0.0)
    }

    @Test
    fun round2RoundsUp() {
        assertEquals(24.44, UsbTempSensorRules.round2(24.4351), 0.0)
    }

    @Test
    fun round2Negative() {
        assertEquals(-1.23, UsbTempSensorRules.round2(-1.234), 0.0)
    }

    @Test
    fun round2NegativeZeroBecomesPositiveZero() {
        val r = UsbTempSensorRules.round2(-0.0)
        assertEquals(0.0, r, 0.0)
        assertTrue(1.0 / r > 0.0)
    }

    @Test
    fun round2SmallNegativeBecomesPositiveZero() {
        val r = UsbTempSensorRules.round2(-0.001)
        assertEquals(0.0, r, 0.0)
        assertTrue(1.0 / r > 0.0)
    }

    @Test
    fun round2AlreadyTwoDecimals() {
        assertEquals(12.34, UsbTempSensorRules.round2(12.34), 0.0)
    }

    /* -------------------------- limits & guides ------------------------- */

    @Test
    fun limitsHasExactlySevenEntries() {
        assertEquals(7, UsbTempSensorRules.LIMITS.size)
    }

    @Test
    fun limitsEntriesAreDistinct() {
        assertEquals(7, UsbTempSensorRules.LIMITS.toSet().size)
    }

    @Test
    fun limitsFunctionReturnsSameList() {
        assertSame(UsbTempSensorRules.LIMITS, UsbTempSensorRules.limits())
    }

    @Test
    fun limitsEntriesAllNonEmpty() {
        UsbTempSensorRules.LIMITS.forEach { assertTrue(it.isNotEmpty()) }
    }

    @Test
    fun limitsFirstMentionsSupportedAndSerialIds() {
        assertTrue(UsbTempSensorRules.LIMITS[0].contains("0c45:7401"))
        assertTrue(UsbTempSensorRules.LIMITS[0].contains("1a86:5523"))
        assertTrue(UsbTempSensorRules.LIMITS[0].contains("usb_serial"))
    }

    @Test
    fun limitsSecondMentionsProtocolAndSentinel() {
        assertTrue(UsbTempSensorRules.LIMITS[1].contains("01 86 ff 01 00 00 00 00"))
        assertTrue(UsbTempSensorRules.LIMITS[1].contains("0x4E 0x20"))
        assertTrue(UsbTempSensorRules.LIMITS[1].contains("SET_REPORT"))
    }

    @Test
    fun guideListZeroMentionsNoDeviceAndUsbList() {
        val g = UsbTempSensorRules.guideList(0)
        assertTrue(g.contains("未发现"))
        assertTrue(g.contains("usb_list"))
    }

    @Test
    fun guideListCountMentionsCountAndAuthorization() {
        val g = UsbTempSensorRules.guideList(2)
        assertTrue(g.contains("2"))
        assertTrue(g.contains("otg_request"))
        assertTrue(g.contains("usb_serial"))
    }

    @Test
    fun guideReadRecognizedMentionsFirmware() {
        val g = UsbTempSensorRules.guideRead(true, "TEMPerGold_V3.1")
        assertTrue(g.contains("TEMPerGold_V3.1"))
        assertTrue(g.contains("解算表"))
    }

    @Test
    fun guideReadUnrecognizedMentionsFirmwareAndHex() {
        val g = UsbTempSensorRules.guideRead(false, "MY_FW")
        assertTrue(g.contains("MY_FW"))
        assertTrue(g.contains("firmwareHex"))
    }

    @Test
    fun guideReadUnrecognizedEmptyFirmware() {
        val g = UsbTempSensorRules.guideRead(false, "")
        assertTrue(g.contains("firmwareHex"))
        assertTrue(g.contains("（空）"))
    }

    /* ------------------------------ constants --------------------------- */

    @Test
    fun firmwareQueryBytes() {
        val expected = bytes(0x01, 0x86, 0xFF, 0x01, 0x00, 0x00, 0x00, 0x00)
        assertTrue(expected.contentEquals(UsbTempSensorRules.FIRMWARE_QUERY))
    }

    @Test
    fun dataQueryBytes() {
        val expected = bytes(0x01, 0x80, 0x33, 0x01, 0x00, 0x00, 0x00, 0x00)
        assertTrue(expected.contentEquals(UsbTempSensorRules.DATA_QUERY))
    }

    @Test
    fun hidIdsExact() {
        assertEquals(
            listOf(0x0c45 to 0x7401, 0x0c45 to 0x7402, 0x413d to 0x2107),
            UsbTempSensorRules.HID_IDS,
        )
    }

    @Test
    fun serialIdsExact() {
        assertEquals(
            listOf(0x1a86 to 0x5523, 0x1a86 to 0xe025),
            UsbTempSensorRules.SERIAL_IDS,
        )
    }

    @Test
    fun protocolConstants() {
        assertEquals(0x01, UsbTempSensorRules.REPORT_ID)
        assertEquals(0x0201, UsbTempSensorRules.SET_REPORT_VALUE)
        assertEquals(200, UsbTempSensorRules.IDLE_MS)
        assertEquals(10, UsbTempSensorRules.MAX_FIRMWARE_ATTEMPTS)
        assertEquals(64, UsbTempSensorRules.MAX_FIRMWARE_CHARS)
        assertEquals(0x4E, UsbTempSensorRules.NO_SENSOR_HI)
        assertEquals(0x20, UsbTempSensorRules.NO_SENSOR_LO)
    }

    @Test
    fun actionAndRangeConstants() {
        assertEquals("list", UsbTempSensorRules.ACTION_LIST)
        assertEquals("read", UsbTempSensorRules.ACTION_READ)
        assertEquals("temper_hid", UsbTempSensorRules.FAMILY_HID)
        assertEquals("temper_serial", UsbTempSensorRules.FAMILY_SERIAL)
        assertEquals(2000, UsbTempSensorRules.DEFAULT_TIMEOUT_MS)
        assertEquals(200..10000, UsbTempSensorRules.TIMEOUT_MS_RANGE)
    }

    @Test
    fun parseAtSentinelAtLaterOffsetReturnsNull() {
        val data = bytes(0, 0, 0x4E, 0x20, 0, 0)
        assertNull(UsbTempSensorRules.parseAt(data, 2, 100.0))
        assertNotNull(UsbTempSensorRules.parseAt(data, 0, 100.0))
    }
}
