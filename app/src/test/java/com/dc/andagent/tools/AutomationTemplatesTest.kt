package com.dc.andagent.tools

import com.dc.andagent.i18n.Lang
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** R119①: 感知自动化联动模板目录（资产 + 工具 + 纯函数规则）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutomationTemplatesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val expectedIds = listOf(
        "wifi_home_backup",
        "charger_night_backup",
        "new_photo_archive",
        "meeting_dnd"
    )
    private val cjk = Regex("[\\u4e00-\\u9fff]")
    private val allowedTools = setOf(
        "sys_triggers_on", "sys_triggers_off", "sys_triggers_read",
        "live_start", "live_stop", "live_list", "live_pause",
        "cron_create", "cron_list", "cron_toggle", "cron_run_now", "cron_delete",
        "script_save", "script_run", "script_read",
        "ssh_connect", "ssh_exec", "ssh_upload", "ssh_download", "ssh_list", "credential_list",
        "album_photos", "album_stats", "image_edit", "image_info", "file_move", "file_copy", "file_list",
        "calendar_events", "calendar_list", "calendar_reminder_check",
        "dnd_set", "dnd_read", "dnd_permission", "notify_send", "battery_detail"
    )

    private fun assetText(): String =
        app.assets.open("automation/templates.json").bufferedReader().use { it.readText() }

    private fun templates(): List<JsonObject> =
        (Json.parseToJsonElement(assetText()) as JsonObject)["templates"]!!.jsonArray.map { it.jsonObject }

    private fun templateById(id: String): JsonObject = templates().first { it["id"]!!.jsonPrimitive.content == id }

    private fun scriptOf(id: String): String {
        val steps = (templateById(id)["steps"] as JsonArray).map { it.jsonObject }
        val save = steps.first { it["tool"]!!.jsonPrimitive.content == "script_save" }
        val argsObj = Json.parseToJsonElement(save["args"]!!.jsonPrimitive.content).jsonObject
        return argsObj["code"]!!.jsonPrimitive.content
    }

    private fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) put(k, v)
    }

    private fun assertLocalized(obj: JsonObject, key: String, where: String) {
        val loc = obj[key] as? JsonObject
        assertNotNull("$where.$key 缺失", loc)
        val locObj = loc!!
        val zh = (locObj["zh"] as? JsonPrimitive)?.content.orEmpty()
        val en = (locObj["en"] as? JsonPrimitive)?.content.orEmpty()
        assertTrue("$where.$key zh 非空", zh.isNotBlank())
        assertTrue("$where.$key en 非空", en.isNotBlank())
        assertTrue("$where.$key zh 含 CJK", cjk.containsMatchIn(zh))
        assertFalse("$where.$key en 不含 CJK", cjk.containsMatchIn(en))
    }

    @Test
    fun assetParsesWithFourTemplatesInOrder() {
        val root = Json.parseToJsonElement(assetText()) as JsonObject
        assertEquals(1, root["version"]!!.jsonPrimitive.int)
        val ids = templates().map { it["id"]!!.jsonPrimitive.content }
        assertEquals(expectedIds, ids)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(expectedIds, AutomationCatalog.ids(app))
        assertEquals(4, AutomationTemplateRules.parseDocument(assetText()).templates.size)
    }

    @Test
    fun everyTemplateHasCompleteHonestStructure() {
        for (t in templates()) {
            val id = t["id"]!!.jsonPrimitive.content
            val where = "template[$id]"
            assertTrue("$where category 非空", t["category"]!!.jsonPrimitive.content.isNotBlank())
            assertLocalized(t, "title", where)
            assertLocalized(t, "summary", where)
            assertLocalized(t, "boundary", where)

            val trigger = t["trigger"] as JsonObject
            val triggerType = trigger["type"]!!.jsonPrimitive.content
            assertTrue("$where trigger.type 非法：$triggerType", triggerType in setOf("sys_event", "cron_poll"))
            assertLocalized(trigger, "detail", "$where.trigger")

            val runtime = t["runtime"]!!.jsonPrimitive.content
            assertTrue("$where runtime 非法：$runtime", runtime in setOf("semi_auto", "poll_only"))

            val steps = (t["steps"] as JsonArray).map { it.jsonObject }
            assertTrue("$where steps 非空", steps.isNotEmpty())
            for ((i, s) in steps.withIndex()) {
                val sw = "$where.steps[$i]"
                val tool = s["tool"]!!.jsonPrimitive.content
                assertTrue("$sw tool 不在允许清单：$tool", tool in allowedTools)
                val argsText = s["args"]!!.jsonPrimitive.content
                val parsedArgs = Json.parseToJsonElement(argsText)
                assertTrue("$sw args 必须为 JSON 对象", parsedArgs is JsonObject)
                assertLocalized(s, "note", sw)
            }

            val tools = (t["tools"] as JsonArray).map { it.jsonPrimitive.content }
            assertTrue("$where tools 非空", tools.isNotEmpty())
            for (tool in tools) assertTrue("$where tools 含未知工具：$tool", tool in allowedTools)
            for (s in steps) {
                assertTrue("$where tools 未覆盖步骤工具 ${s["tool"]}", tools.contains(s["tool"]!!.jsonPrimitive.content))
            }

            val requires = t["requires"] as JsonObject
            val perms = (requires["permissions"] as JsonArray).map { it.jsonPrimitive.content }
            for (p in perms) assertTrue("$where permission 非法：$p", p.startsWith("android.permission."))
            assertLocalized(requires, "notes", "$where.requires")
        }
    }

    @Test
    fun pollTemplatesAreHonestAboutPolling() {
        for (id in listOf("new_photo_archive", "meeting_dnd")) {
            val t = templateById(id)
            assertEquals("cron_poll", t["trigger"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("poll_only", t["runtime"]!!.jsonPrimitive.content)
            val boundary = t["boundary"]!!.jsonObject
            assertTrue("$id zh boundary 应说明轮询", boundary["zh"]!!.jsonPrimitive.content.contains("轮询"))
            assertTrue("$id en boundary 应说明 poll", boundary["en"]!!.jsonPrimitive.content.lowercase().contains("poll"))
        }
        assertEquals("sys_event", templateById("wifi_home_backup")["trigger"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("semi_auto", templateById("wifi_home_backup")["runtime"]!!.jsonPrimitive.content)
        assertEquals("sys_event", templateById("charger_night_backup")["trigger"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("semi_auto", templateById("charger_night_backup")["runtime"]!!.jsonPrimitive.content)
    }

    @Test
    fun toolMetadataAndSchema() {
        val tool = AutomationTemplatesTool(app)
        assertEquals("automation_templates", tool.name)
        assertFalse(tool.destructive)
        val props = tool.parameters.jsonObject["properties"]!!.jsonObject.keys
        assertEquals(setOf("action", "id", "lang"), props)
        for (id in expectedIds) assertTrue("description 应列出 $id", tool.description.contains(id))
        assertTrue(tool.description.contains("只读"))
        assertTrue(tool.description.contains("不会自动执行"))
        assertTrue(tool.description.contains("sys_triggers 只落事件"))
        assertTrue(tool.description.contains("无系统级日历/相册监听"))
        assertTrue(tool.description.contains("cron 定时脚本轮询"))
        assertTrue(tool.description.contains("500ms"))
        assertTrue(tool.description.contains("外层等待 1500ms"))
        assertFalse(tool.description.contains("硬超时"))
    }

    @Test
    fun scriptsUseIifeAndNoLiveRoute() {
        for (t in templates()) {
            val id = t["id"]!!.jsonPrimitive.content
            val tools = (t["tools"] as JsonArray).map { it.jsonPrimitive.content }
            assertFalse("$id tools 不应包含 live_start", tools.contains("live_start"))
            val steps = (t["steps"] as JsonArray).map { it.jsonObject }
            assertFalse(
                "$id steps 不应包含 live_start",
                steps.any { it["tool"]!!.jsonPrimitive.content == "live_start" }
            )
            for ((i, s) in steps.withIndex()) {
                val argsObj = Json.parseToJsonElement(s["args"]!!.jsonPrimitive.content).jsonObject
                val code = (argsObj["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val trimmed = code.trim()
                assertFalse("$id.steps[$i] 脚本不得以顶层 return 开头", trimmed.startsWith("return"))
                assertTrue(
                    "$id.steps[$i] 脚本应以 IIFE 包裹（(function 或 (()=>）",
                    trimmed.startsWith("(function") || trimmed.startsWith("(()=>")
                )
                assertTrue("$id.steps[$i] IIFE 脚本应以 )() 收尾", trimmed.endsWith(")()"))
            }
        }
        val wifiTools = (templateById("wifi_home_backup")["tools"] as JsonArray).map { it.jsonPrimitive.content }
        assertTrue("wifi_home_backup tools 应含 cron_create", wifiTools.contains("cron_create"))
        assertFalse("wifi_home_backup tools 不含 live_start", wifiTools.contains("live_start"))
        val chargerTools = (templateById("charger_night_backup")["tools"] as JsonArray).map { it.jsonPrimitive.content }
        assertFalse("charger_night_backup tools 不含 live_start", chargerTools.contains("live_start"))

        val wifiBoundary = templateById("wifi_home_backup")["boundary"]!!.jsonObject
        assertTrue(wifiBoundary["zh"]!!.jsonPrimitive.content.contains("cron"))
        assertTrue(wifiBoundary["zh"]!!.jsonPrimitive.content.contains("500ms"))
        assertTrue(wifiBoundary["zh"]!!.jsonPrimitive.content.contains("外层等待 1500ms"))
        assertTrue(wifiBoundary["en"]!!.jsonPrimitive.content.contains("500ms"))
        assertTrue(wifiBoundary["en"]!!.jsonPrimitive.content.contains("outer wait 1500ms"))
        assertFalse(wifiBoundary["zh"]!!.jsonPrimitive.content.contains("硬超时"))
        val chargerBoundary = templateById("charger_night_backup")["boundary"]!!.jsonObject
        assertFalse(chargerBoundary["zh"]!!.jsonPrimitive.content.contains("live"))
        assertFalse(chargerBoundary["en"]!!.jsonPrimitive.content.contains("live"))
    }

    @Test
    fun scriptDestructiveCallsAreHonestAboutNoPerCallConfirmation() {
        val meeting = templateById("meeting_dnd")["boundary"]!!.jsonObject
        assertTrue(meeting["zh"]!!.jsonPrimitive.content.contains("不逐次确认"))
        assertTrue(meeting["en"]!!.jsonPrimitive.content.contains("without per-call confirmation"))
        assertTrue(meeting["zh"]!!.jsonPrimitive.content.contains("dnd_permission"))
        assertTrue(meeting["en"]!!.jsonPrimitive.content.contains("dnd_permission"))

        val photo = templateById("new_photo_archive")["boundary"]!!.jsonObject
        assertTrue(photo["zh"]!!.jsonPrimitive.content.contains("不逐次确认"))
        assertTrue(photo["en"]!!.jsonPrimitive.content.contains("without per-call confirmation"))
        assertTrue(photo["zh"]!!.jsonPrimitive.content.contains("file_move"))
        assertTrue(photo["zh"]!!.jsonPrimitive.content.contains("content://"))
        assertTrue(photo["en"]!!.jsonPrimitive.content.contains("content://"))
    }

    @Test
    fun listDefaultsAndRespectsLang() {
        val tool = AutomationTemplatesTool(app)
        val zh = runBlocking { tool.execute(args("lang" to "zh")) }
        val zhJson = Json.parseToJsonElement(zh).jsonObject
        assertEquals(4, zhJson["count"]!!.jsonPrimitive.int)
        val zhList = zhJson["templates"]!!.jsonArray.map { it.jsonObject }
        assertEquals(expectedIds, zhList.map { it["id"]!!.jsonPrimitive.content })
        val zhTitle = zhList.first()["title"]!!.jsonPrimitive.content
        assertTrue("zh title 应含中文", cjk.containsMatchIn(zhTitle))
        assertTrue(zhJson["note"]!!.jsonPrimitive.content.contains("不会自动执行"))
        for (item in zhList) {
            assertTrue(item.containsKey("summary"))
            assertTrue(item.containsKey("trigger"))
            assertTrue(item.containsKey("tools"))
            assertTrue(item.containsKey("runtime"))
            assertTrue(item.containsKey("requires"))
        }

        val en = runBlocking { tool.execute(args("action" to "list", "lang" to "en")) }
        val enJson = Json.parseToJsonElement(en).jsonObject
        assertEquals(4, enJson["count"]!!.jsonPrimitive.int)
        val enList = enJson["templates"]!!.jsonArray.map { it.jsonObject }
        val enTitle = enList.first()["title"]!!.jsonPrimitive.content
        assertFalse("en title 不应含中文", cjk.containsMatchIn(enTitle))
        assertTrue(enJson["note"]!!.jsonPrimitive.content.contains("never execute automatically"))
    }

    @Test
    fun defaultLangFollowsUiLanguageAndSwitchesImmediately() {
        val original = Lang.mode()
        val tool = AutomationTemplatesTool(app)
        try {
            Lang.setMode(app, "zh")
            val zh = runBlocking { tool.execute(buildJsonObject {}) }
            val zhTitle = Json.parseToJsonElement(zh).jsonObject["templates"]!!.jsonArray
                .first().jsonObject["title"]!!.jsonPrimitive.content
            assertTrue(cjk.containsMatchIn(zhTitle))
            Lang.setMode(app, "en")
            val en = runBlocking { tool.execute(buildJsonObject {}) }
            val enTitle = Json.parseToJsonElement(en).jsonObject["templates"]!!.jsonArray
                .first().jsonObject["title"]!!.jsonPrimitive.content
            assertFalse(cjk.containsMatchIn(enTitle))
        } finally {
            Lang.setMode(app, original)
        }
    }

    @Test
    fun detailMatchesIdCaseInsensitivelyAndTrims() {
        val tool = AutomationTemplatesTool(app)
        val res = runBlocking {
            tool.execute(args("action" to "detail", "id" to " WiFi_Home_Backup ", "lang" to "en"))
        }
        val obj = Json.parseToJsonElement(res).jsonObject
        assertEquals("wifi_home_backup", obj["id"]!!.jsonPrimitive.content)
        val title = obj["title"]!!.jsonPrimitive.content
        assertFalse(cjk.containsMatchIn(title))
        val steps = obj["steps"]!!.jsonArray
        assertTrue(steps.isNotEmpty())
        val first = steps.first().jsonObject
        assertEquals("sys_triggers_on", first["tool"]!!.jsonPrimitive.content)
        assertTrue(first.containsKey("args"))
        assertTrue(first.containsKey("note"))
        assertTrue(obj.containsKey("trigger"))
        assertTrue(obj.containsKey("tools"))
        assertTrue(obj.containsKey("requires"))
        assertTrue(obj.containsKey("runtime"))
        assertTrue(obj.containsKey("boundary"))
    }

    @Test
    fun unknownIdReturnsErrorWithEchoAndAvailableIds() {
        val tool = AutomationTemplatesTool(app)
        val res = runBlocking { tool.execute(args("action" to "detail", "id" to "nope")) }
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("id=nope"))
        for (id in expectedIds) assertTrue("错误应列出可用 id $id", res.contains(id))
        assertFalse("不得回落返回模板内容", res.contains("\"steps\""))
        assertFalse(res.contains("连家 WiFi"))
    }

    @Test
    fun invalidActionAndMissingIdReturnError() {
        val tool = AutomationTemplatesTool(app)
        // 错误文案随 lang 本地化：本机 Robolectric 默认 Locale 为 en，这里显式固定 zh 断言中文路径
        // （英文路径由 englishErrorsHaveNoCjk 覆盖）。
        val badAction = runBlocking { tool.execute(args("action" to "remove", "lang" to "zh")) }
        assertTrue(badAction.startsWith("ERROR:"))
        assertTrue(badAction.contains("remove"))
        assertTrue(badAction.contains("list"))
        assertTrue(badAction.contains("detail"))
        assertTrue(badAction.contains("只能为"))

        val missingId = runBlocking { tool.execute(args("action" to "detail", "lang" to "zh")) }
        assertTrue(missingId.startsWith("ERROR:"))
        assertTrue(missingId.contains("需要 id"))
        for (id in expectedIds) assertTrue(missingId.contains(id))
    }

    @Test
    fun rulesNormalizeLangAndId() {
        assertEquals("zh", AutomationTemplateRules.normalizeLang("zh-CN"))
        assertEquals("zh", AutomationTemplateRules.normalizeLang("ZH"))
        assertEquals("en", AutomationTemplateRules.normalizeLang("en-US"))
        assertEquals("en", AutomationTemplateRules.normalizeLang("", "en"))
        assertEquals("zh", AutomationTemplateRules.normalizeLang("fr", "zh"))
        assertEquals("en", AutomationTemplateRules.normalizeLang(null, "en-US"))
        assertEquals("wifi_home_backup", AutomationTemplateRules.normalizeId("  WiFi_Home_Backup "))
        assertEquals("", AutomationTemplateRules.normalizeId("   "))
    }

    @Test
    fun malformedAssetThrowsInsteadOfReturningEmptyCatalog() {
        val failed = runCatching { AutomationTemplateRules.parseDocument("{not json") }
        assertTrue(failed.isFailure)
        val missing = runCatching { AutomationTemplateRules.parseDocument("{\"version\":1,\"templates\":[]}") }
        assertTrue(missing.isFailure)
    }

    @Test
    fun sharedArgsAreAsciiOnly() {
        for (t in templates()) {
            val id = t["id"]!!.jsonPrimitive.content
            val steps = (t["steps"] as JsonArray).map { it.jsonObject }
            for ((i, s) in steps.withIndex()) {
                val argsText = s["args"]!!.jsonPrimitive.content
                assertTrue("$id.steps[$i] args 应仅含 ASCII（逐字符 <= 0x7F）", argsText.all { it.code <= 0x7F })
                assertFalse("$id.steps[$i] args 不应含 CJK", cjk.containsMatchIn(argsText))
                val parsed = Json.parseToJsonElement(argsText).jsonObject
                val code = (parsed["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (code != null) {
                    assertTrue("$id.steps[$i] 脚本源码应仅含 ASCII（逐字符 <= 0x7F）", code.all { it.code <= 0x7F })
                    assertFalse("$id.steps[$i] 脚本源码不应含 CJK", cjk.containsMatchIn(code))
                }
            }
        }
    }

    @Test
    fun englishOutputsHaveNoCjk() {
        val tool = AutomationTemplatesTool(app)
        val list = runBlocking { tool.execute(args("action" to "list", "lang" to "en")) }
        assertFalse("list en 输出不应含 CJK", cjk.containsMatchIn(list))
        for (id in expectedIds) {
            val detail = runBlocking {
                tool.execute(args("action" to "detail", "id" to id, "lang" to "en"))
            }
            assertTrue("$id detail en 应返回模板", detail.contains("\"id\":\"$id\""))
            assertFalse("$id detail en 输出不应含 CJK", cjk.containsMatchIn(detail))
        }
    }

    @Test
    fun englishErrorsHaveNoCjk() {
        val tool = AutomationTemplatesTool(app)
        val unknown = runBlocking {
            tool.execute(args("action" to "detail", "id" to "nope", "lang" to "en"))
        }
        val missing = runBlocking {
            tool.execute(args("action" to "detail", "lang" to "en"))
        }
        val badAction = runBlocking {
            tool.execute(args("action" to "remove", "lang" to "en"))
        }
        for ((label, res) in listOf("unknown" to unknown, "missing" to missing, "badAction" to badAction)) {
            assertTrue("$label 应以 ERROR: 开头", res.startsWith("ERROR:"))
            assertFalse("$label en 错误不应含 CJK：$res", cjk.containsMatchIn(res))
        }
        assertTrue(unknown.contains("unknown template id=nope"))
        assertTrue(missing.contains("requires id"))
        assertTrue(badAction.contains("must be list or detail"))
    }

    @Test
    fun cronPayloadMatchesSavedScriptName() {
        for (t in templates()) {
            val id = t["id"]!!.jsonPrimitive.content
            val steps = (t["steps"] as JsonArray).map { it.jsonObject }
            val saveArgs = Json.parseToJsonElement(
                steps.first { it["tool"]!!.jsonPrimitive.content == "script_save" }["args"]!!.jsonPrimitive.content
            ).jsonObject
            val cronArgs = Json.parseToJsonElement(
                steps.first { it["tool"]!!.jsonPrimitive.content == "cron_create" }["args"]!!.jsonPrimitive.content
            ).jsonObject
            val scriptName = saveArgs["name"]!!.jsonPrimitive.content
            val payload = cronArgs["payload"]!!.jsonPrimitive.content
            assertEquals("$id cron payload 应等于脚本名", scriptName, payload)
            assertTrue("$id 脚本名应为固定 .js 文件名", scriptName.endsWith(".js"))
            assertFalse("$id 脚本名不应含占位符", scriptName.contains("<") || scriptName.contains(">"))
            assertFalse("$id 脚本名不应含 CJK", cjk.containsMatchIn(scriptName))
        }
    }

    @Test
    fun templatesEncodeReviewFixes() {
        val photoTools = (templateById("new_photo_archive")["tools"] as JsonArray).map { it.jsonPrimitive.content }
        assertFalse("photo tools 不含 file_move", photoTools.contains("file_move"))
        assertTrue(photoTools.contains("album_photos"))
        assertTrue(photoTools.contains("image_edit"))
        val photoScript = scriptOf("new_photo_archive")
        for (needle in listOf("done_ids", "CAP=200", "savedPath", "ERROR:", "andagent_edit_", "bucket", "AndAgent")) {
            assertTrue("photo 脚本应含 $needle", photoScript.contains(needle))
        }
        assertFalse("photo 脚本不应调用 file_move", photoScript.contains("file_move"))

        val chargerTools = (templateById("charger_night_backup")["tools"] as JsonArray).map { it.jsonPrimitive.content }
        assertTrue("charger tools 应含 battery_detail", chargerTools.contains("battery_detail"))
        val chargerScript = scriptOf("charger_night_backup")
        for (needle in listOf("battery_detail", "charging", "power_disconnected", "uploadedPath=")) {
            assertTrue("charger 脚本应含 $needle", chargerScript.contains(needle))
        }
        val chargerRequires = templateById("charger_night_backup")["requires"]!!.jsonObject["notes"]!!.jsonObject
        assertTrue(chargerRequires["zh"]!!.jsonPrimitive.content.contains("battery_detail"))

        val wifiScript = scriptOf("wifi_home_backup")
        for (needle in listOf("uploadedPath=", "backup-", "read_error")) {
            assertTrue("wifi 脚本应含 $needle", wifiScript.contains(needle))
        }

        val meetingScript = scriptOf("meeting_dnd")
        for (needle in listOf("active_until", "43200000", "WRITTEN:", "dnd_failed")) {
            assertTrue("meeting 脚本应含 $needle", meetingScript.contains(needle))
        }
    }

    @Test
    fun sshPlaceholdersSeparateCredentialAndSession() {
        assertFalse("资产不应再出现 <SSH_NICKNAME>", assetText().contains("<SSH_NICKNAME>"))
        for (t in templates()) {
            val id = t["id"]!!.jsonPrimitive.content
            val steps = (t["steps"] as JsonArray).map { it.jsonObject }
            for ((i, s) in steps.withIndex()) {
                val argsText = s["args"]!!.jsonPrimitive.content
                assertFalse("$id.steps[$i] 共享字段不应含 <SSH_NICKNAME>", argsText.contains("<SSH_NICKNAME>"))
            }
        }
        for (id in listOf("wifi_home_backup", "charger_night_backup")) {
            val t = templateById(id)
            val steps = (t["steps"] as JsonArray).map { it.jsonObject }
            val allArgs = steps.joinToString("\n") { it["args"]!!.jsonPrimitive.content }
            assertTrue("$id 共享字段应含 <SSH_CREDENTIAL_NICKNAME>", allArgs.contains("<SSH_CREDENTIAL_NICKNAME>"))
            assertTrue("$id 共享字段应含 <SSH_SESSION_NICKNAME>", allArgs.contains("<SSH_SESSION_NICKNAME>"))
            val script = scriptOf(id)
            assertTrue("$id 脚本 ssh_upload 应使用会话别名", script.contains("<SSH_SESSION_NICKNAME>"))
            assertFalse("$id 脚本不应再含 <SSH_NICKNAME>", script.contains("<SSH_NICKNAME>"))

            val zhRequires = t["requires"]!!.jsonObject["notes"]!!.jsonObject["zh"]!!.jsonPrimitive.content
            val zhSaveNote = steps.first { it["tool"]!!.jsonPrimitive.content == "script_save" }["note"]!!
                .jsonObject["zh"]!!.jsonPrimitive.content
            for ((label, text) in listOf(
                "$id.requires.notes" to zhRequires,
                "$id.script_save.note" to zhSaveNote
            )) {
                assertTrue("$label 应含 credential", text.contains("credential"))
                assertTrue("$label 应解释会话别名", text.contains("nickname") || text.contains("会话"))
                assertTrue("$label 应含 <SSH_CREDENTIAL_NICKNAME>", text.contains("<SSH_CREDENTIAL_NICKNAME>"))
                assertTrue("$label 应含 <SSH_SESSION_NICKNAME>", text.contains("<SSH_SESSION_NICKNAME>"))
            }
        }
    }

    @Test
    fun secondReviewPhotoAndChargerHonesty() {
        val photoBoundary = templateById("new_photo_archive")["boundary"]!!.jsonObject
        assertTrue(photoBoundary["zh"]!!.jsonPrimitive.content.contains("andagent_edit_"))
        assertTrue(photoBoundary["zh"]!!.jsonPrimitive.content.contains("AndAgent"))
        assertTrue(photoBoundary["zh"]!!.jsonPrimitive.content.contains("不会重复归档"))
        assertTrue(photoBoundary["en"]!!.jsonPrimitive.content.contains("andagent_edit_"))
        assertTrue(photoBoundary["en"]!!.jsonPrimitive.content.contains("AndAgent"))

        val chargerBoundary = templateById("charger_night_backup")["boundary"]!!.jsonObject
        val zh = chargerBoundary["zh"]!!.jsonPrimitive.content
        val en = chargerBoundary["en"]!!.jsonPrimitive.content
        assertTrue(zh.contains("不会自动在次日重试"))
        assertTrue(zh.contains("cron_run_now"))
        assertFalse(zh.contains("并在次日重试"))
        assertTrue(en.contains("not retried automatically the next day"))
        assertFalse(en.contains("retried the next day"))
        for (key in listOf("summary", "boundary")) {
            val loc = templateById("charger_night_backup")[key]!!.jsonObject
            assertFalse("charger.$key zh 不应承诺次日重试", loc["zh"]!!.jsonPrimitive.content.contains("并在次日重试"))
            assertFalse("charger.$key en 不应承诺次日重试", loc["en"]!!.jsonPrimitive.content.contains("retried the next day"))
        }
        val chargerRequires = templateById("charger_night_backup")["requires"]!!.jsonObject["notes"]!!.jsonObject
        assertFalse(chargerRequires["zh"]!!.jsonPrimitive.content.contains("并在次日重试"))
        assertFalse(chargerRequires["en"]!!.jsonPrimitive.content.contains("retried the next day"))
    }
}
