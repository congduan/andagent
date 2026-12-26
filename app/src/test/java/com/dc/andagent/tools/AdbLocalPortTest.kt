package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R102：adb_local_port 纯 JVM 规则覆盖（不引 Robolectric）。 */
class AdbLocalPortTest {

    @Test
    fun isAvailableBoundaries() {
        assertFalse(AdbLocalPortRules.isAvailable(-1))
        assertFalse(AdbLocalPortRules.isAvailable(0))
        assertTrue(AdbLocalPortRules.isAvailable(1))
        assertTrue(AdbLocalPortRules.isAvailable(5555))
        assertTrue(AdbLocalPortRules.isAvailable(65535))
        assertFalse(AdbLocalPortRules.isAvailable(65536))
    }

    @Test
    fun guidanceWithPortMentionsActualLoopbackPort() {
        val g = AdbLocalPortRules.guidance(37811)
        assertTrue(g.contains("127.0.0.1:37811"))
        assertTrue(g.contains("无线调试"))
        assertTrue(g.contains("Wireless debugging"))
    }

    @Test
    fun guidanceWithoutPortAsksUserToReadPort() {
        val g = AdbLocalPortRules.guidance(-1)
        assertFalse(g.contains("127.0.0.1:0"))
        assertFalse(g.contains("127.0.0.1:-1"))
        assertTrue(g.contains("开发者选项"))
        assertTrue(g.contains("无线调试"))
        assertTrue(g.contains("Developer options"))
    }

    @Test
    fun stepsAlwaysExactlyFive() {
        assertEquals(5, AdbLocalPortRules.steps(37811).size)
        assertEquals(5, AdbLocalPortRules.steps(-1).size)
        assertEquals(5, AdbLocalPortRules.steps(0).size)
    }

    @Test
    fun stepsContainAdbWorkflowAndShellIdentity() {
        val joined = AdbLocalPortRules.steps(37811).joinToString("\n")
        assertTrue(joined.contains("adb_pair"))
        assertTrue(joined.contains("adb_connect"))
        assertTrue(joined.contains("adb_shell"))
        assertTrue(joined.contains("command=\"id\""))
        assertTrue(joined.contains("uid=2000"))
        assertTrue(joined.contains("pm grant"))
        assertTrue(joined.contains("appops set"))
        assertTrue(joined.contains("settings put"))
    }

    @Test
    fun stepsUseDetectedPortWhenAvailable() {
        val joined = AdbLocalPortRules.steps(37811).joinToString("\n")
        assertTrue(joined.contains("37811"))
        assertTrue(joined.contains("127.0.0.1:37811"))
    }

    @Test
    fun stepsUsePlaceholderWhenPortMissing() {
        val joined = AdbLocalPortRules.steps(-1).joinToString("\n")
        assertTrue(joined.contains("<主端口>"))
        assertFalse(joined.contains("port=-1"))
        assertFalse(joined.contains("127.0.0.1:0"))
    }

    @Test
    fun statusJsonAvailableEchoesPortAndFields() {
        val obj = Json.parseToJsonElement(AdbLocalPortRules.statusJson(37811, 1)).jsonObject
        assertEquals("loopback-adb", obj["backend"]!!.jsonPrimitive.content)
        assertTrue(obj["available"]!!.jsonPrimitive.boolean)
        assertEquals(37811, obj["port"]!!.jsonPrimitive.int)
        assertEquals(1, obj["adbEnabled"]!!.jsonPrimitive.int)
        val detail = obj["detail"]!!.jsonPrimitive.content
        assertTrue(detail.contains("37811"))
        assertTrue(detail.contains("adb_connect(127.0.0.1, 37811)"))
        assertTrue(detail.contains("已检测到"))
        assertTrue(detail.contains("Local Wireless debugging port"))
        val steps = obj["steps"]!!.jsonArray
        assertEquals(5, steps.size)
        assertTrue(steps.all { it.jsonPrimitive.isString })
    }

    @Test
    fun statusJsonUnavailableReportsHonestly() {
        val obj = Json.parseToJsonElement(AdbLocalPortRules.statusJson(-1, -1)).jsonObject
        assertEquals("loopback-adb", obj["backend"]!!.jsonPrimitive.content)
        assertFalse(obj["available"]!!.jsonPrimitive.boolean)
        assertEquals(-1, obj["port"]!!.jsonPrimitive.int)
        assertEquals(-1, obj["adbEnabled"]!!.jsonPrimitive.int)
        val detail = obj["detail"]!!.jsonPrimitive.content
        assertTrue(detail.contains("开发者选项"))
        assertTrue(detail.contains("Developer options"))
        assertFalse(detail.contains("127.0.0.1:0"))
        assertEquals(AdbLocalPortRules.guidance(-1), detail)
        val steps = obj["steps"]!!.jsonArray
        assertEquals(5, steps.size)
        assertTrue(steps.any { it.jsonPrimitive.content.contains("<主端口>") })
    }

    /** 越界端口（如 65536）与「读不到」同等对待：判不可用、不写进引导与步骤，JSON 原值回显。 */
    @Test
    fun outOfRangePortTreatedAsUnavailableEverywhere() {
        val g = AdbLocalPortRules.guidance(65536)
        assertFalse(g.contains("65536"))
        assertTrue(g.contains("开发者选项"))
        val joined = AdbLocalPortRules.steps(65536).joinToString("\n")
        assertEquals(5, AdbLocalPortRules.steps(65536).size)
        assertTrue(joined.contains("<主端口>"))
        assertFalse(joined.contains("65536"))
        val obj = Json.parseToJsonElement(AdbLocalPortRules.statusJson(65536, 1)).jsonObject
        assertFalse(obj["available"]!!.jsonPrimitive.boolean)
        assertEquals(65536, obj["port"]!!.jsonPrimitive.int)
        assertEquals(1, obj["adbEnabled"]!!.jsonPrimitive.int)
        assertEquals(AdbLocalPortRules.guidance(65536), obj["detail"]!!.jsonPrimitive.content)
        assertTrue(obj["steps"]!!.jsonArray.any { it.jsonPrimitive.content.contains("<主端口>") })
    }
}
