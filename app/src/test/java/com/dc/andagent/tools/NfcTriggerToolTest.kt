package com.dc.andagent.tools

import android.app.Activity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** R161: nfc_trigger 工具层测试（离线登记、写卡闸门、test 预览一致性、remove）。 */
@RunWith(RobolectricTestRunner::class)
class NfcTriggerToolTest {
    private val uid = "04:A3:FF"

    @Before
    fun reset() {
        NfcTagCache.clear()
    }

    private fun store(): NfcTriggerStore = NfcTriggerStore(RuntimeEnvironment.getApplication())

    private fun tool(s: NfcTriggerStore): NfcTriggerTool {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        return NfcTriggerTool(NfcSession(activity) {}, s)
    }

    private fun call(t: NfcTriggerTool, vararg args: Pair<String, JsonElement>): String =
        runBlocking { t.execute(JsonObject(args.toMap())) }

    private fun arg(s: String): JsonElement = JsonPrimitive(s)
    private fun arg(b: Boolean): JsonElement = JsonPrimitive(b)

    @Test fun offlineRegisterThenListThenReplace() {
        val s = store()
        val t = tool(s)
        val res = call(t, "action" to arg("register"), "uid" to arg(uid), "prompt" to arg("开灯"))
        assertFalse(res.startsWith("ERROR:"))
        val obj = Json.parseToJsonElement(res).jsonObject
        assertTrue(obj["ok"]!!.jsonPrimitive.boolean)
        assertFalse(obj["replaced"]!!.jsonPrimitive.boolean)
        assertFalse(obj["stickerWritten"]!!.jsonPrimitive.boolean)

        val list = Json.parseToJsonElement(call(t, "action" to arg("list"))).jsonObject
        assertEquals(1, list["count"]!!.jsonPrimitive.int)

        val again = call(t, "action" to arg("register"), "uid" to arg(uid), "prompt" to arg("关灯"))
        assertFalse(again.startsWith("ERROR:"))
        val againObj = Json.parseToJsonElement(again).jsonObject
        assertTrue(againObj["ok"]!!.jsonPrimitive.boolean)
        assertTrue(againObj["replaced"]!!.jsonPrimitive.boolean)
        assertEquals(1, s.list().size)
        assertEquals("关灯", s.get(uid)!!.prompt)
    }

    @Test fun writeStickerWithUidIsRejected() {
        val t = tool(store())
        val res = call(
            t,
            "action" to arg("register"),
            "uid" to arg(uid),
            "prompt" to arg("开灯"),
            "write_sticker" to arg(true),
            "confirm" to arg(true),
        )
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("不能与 uid 同时使用"))
    }

    @Test fun writeStickerWithoutConfirmIsRejected() {
        val t = tool(store())
        val res = call(
            t,
            "action" to arg("register"),
            "prompt" to arg("开灯"),
            "write_sticker" to arg(true),
        )
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("confirm=true"))
    }

    @Test fun registerRejectsEmptyAndOverlongPrompt() {
        val t = tool(store())
        val empty = call(t, "action" to arg("register"), "uid" to arg(uid), "prompt" to arg(""))
        assertTrue(empty.startsWith("ERROR:"))
        val tooLong = call(
            t,
            "action" to arg("register"),
            "uid" to arg(uid),
            "prompt" to arg("x".repeat(NfcTriggerRules.MAX_PROMPT_CHARS + 1)),
        )
        assertTrue(tooLong.startsWith("ERROR:"))
    }

    @Test fun testPreviewMatchesEnabledAndDisabledAndDoesNotMutate() {
        val s = store()
        val t = tool(s)
        call(t, "action" to arg("register"), "uid" to arg(uid), "prompt" to arg("开灯"))
        val enabled = s.get(uid)!!
        val enabledTest = Json.parseToJsonElement(
            call(t, "action" to arg("test"), "uid" to arg(uid)),
        ).jsonObject
        assertEquals(NfcTriggerRules.runPrompt(enabled), enabledTest["wouldInject"]!!.jsonPrimitive.content)
        assertTrue(enabledTest["executes"]!!.jsonPrimitive.boolean)
        assertEquals(0, s.get(uid)!!.runCount)

        call(t, "action" to arg("disable"), "uid" to arg(uid))
        val disabled = s.get(uid)!!
        val disabledTest = Json.parseToJsonElement(
            call(t, "action" to arg("test"), "uid" to arg(uid)),
        ).jsonObject
        assertEquals(NfcTriggerRules.disabledPrompt(disabled), disabledTest["wouldInject"]!!.jsonPrimitive.content)
        assertFalse(disabledTest["executes"]!!.jsonPrimitive.boolean)
        assertEquals(enabled.runCount, s.get(uid)!!.runCount)
        assertEquals(disabled.runCount, s.get(uid)!!.runCount)
    }

    @Test fun removeDeletesBindingAndUnknownUidErrors() {
        val s = store()
        val t = tool(s)
        call(t, "action" to arg("register"), "uid" to arg(uid), "prompt" to arg("开灯"))
        val removed = Json.parseToJsonElement(
            call(t, "action" to arg("remove"), "uid" to arg(uid)),
        ).jsonObject
        assertTrue(removed["removed"]!!.jsonPrimitive.boolean)
        val list = Json.parseToJsonElement(call(t, "action" to arg("list"))).jsonObject
        assertEquals(0, list["count"]!!.jsonPrimitive.int)

        val unknown = call(t, "action" to arg("remove"), "uid" to arg("AA:BB"))
        assertTrue(unknown.startsWith("ERROR:"))
        assertTrue(unknown.contains("未找到"))
    }
}
