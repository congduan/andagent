package com.dc.andagent.tools

import android.content.Context
import com.dc.andagent.i18n.Lang
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** R119②: 联动模板配置（占位符规则 + KV 持久化 + 工具 + 诚实边界）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutomationSetupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val cjk = Regex("[\\u4e00-\\u9fff]")
    private val fixedNow = 1_700_000_000_000L
    private val expectedIds = listOf(
        "wifi_home_backup",
        "charger_night_backup",
        "new_photo_archive",
        "meeting_dnd"
    )

    @Before
    fun setUp() {
        app.getSharedPreferences(KvStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun tpl(id: String): AutomationTemplate = AutomationCatalog.findRaw(app, id, "en")!!

    private fun tool(now: () -> Long = { fixedNow }): AutomationSetupTool = AutomationSetupTool(app, now)

    private fun strArgs(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) put(k, v)
    }

    private fun exec(t: AutomationSetupTool, args: JsonObject): String = runBlocking { t.execute(args) }

    private fun parseObj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content
    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int
    private fun JsonObject.long(key: String): Long = this[key]!!.jsonPrimitive.long
    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean
    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject
    private fun JsonObject.arr(key: String): JsonArray = this[key]!!.jsonArray
    private fun JsonArray.strings(): List<String> = map { it.jsonPrimitive.content }

    private fun storedConfig(id: String): JsonObject? {
        val el = KvStore(app).get(AutomationSetupRules.NAMESPACE, id) ?: return null
        return Json.parseToJsonElement(el.toString()).jsonObject
    }

    // ---- placeholders ----

    @Test
    fun placeholdersMatchAssetsInOrder() {
        assertEquals(
            listOf(
                "HOME_WIFI_SSID",
                "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
                "NAS_REMOTE_DIR",
                "SSH_SESSION_NICKNAME",
                "SSH_CREDENTIAL_NICKNAME"
            ),
            AutomationSetupRules.templatePlaceholders(tpl("wifi_home_backup"))
        )
        assertEquals(
            listOf(
                "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
                "NAS_REMOTE_DIR",
                "SSH_SESSION_NICKNAME",
                "SSH_CREDENTIAL_NICKNAME",
                "CRON_TASK_ID"
            ),
            AutomationSetupRules.templatePlaceholders(tpl("charger_night_backup"))
        )
        assertEquals(emptyList<String>(), AutomationSetupRules.templatePlaceholders(tpl("new_photo_archive")))
        assertEquals(
            listOf("WINDOW_START_YYYY_MM_DD_HH_MM", "WINDOW_END_YYYY_MM_DD_HH_MM"),
            AutomationSetupRules.templatePlaceholders(tpl("meeting_dnd"))
        )
    }

    @Test
    fun runtimePlaceholdersAreExtractedAndExcludedFromEditable() {
        assertEquals(setOf("CRON_TASK_ID"), AutomationSetupRules.RUNTIME_TOKENS)
        val charger = tpl("charger_night_backup")
        assertEquals(listOf("CRON_TASK_ID"), AutomationSetupRules.runtimePlaceholders(charger))
        assertEquals(
            listOf(
                "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
                "NAS_REMOTE_DIR",
                "SSH_SESSION_NICKNAME",
                "SSH_CREDENTIAL_NICKNAME"
            ),
            AutomationSetupRules.editablePlaceholders(charger)
        )
        assertTrue(AutomationSetupRules.runtimePlaceholders(tpl("meeting_dnd")).isEmpty())
        assertTrue(AutomationSetupRules.runtimePlaceholders(tpl("wifi_home_backup")).isEmpty())
        assertTrue(AutomationSetupRules.editablePlaceholders(tpl("new_photo_archive")).isEmpty())
    }

    @Test
    fun placeholdersInDedupsAndIgnoresLowercaseHtml() {
        assertEquals(
            listOf("HOME_WIFI_SSID", "NAS_REMOTE_DIR"),
            AutomationSetupRules.placeholdersIn("<b>hi</b> <HOME_WIFI_SSID> <HOME_WIFI_SSID> <NAS_REMOTE_DIR> <lower_case>")
        )
    }

    // ---- normalization & validation ----

    @Test
    fun normalizeParamKeyTrimsStripsAnglesAndUppercases() {
        assertEquals("HOME_WIFI_SSID", AutomationSetupRules.normalizeParamKey("<home_wifi_ssid>"))
        assertEquals("HOME_WIFI_SSID", AutomationSetupRules.normalizeParamKey("  <Home_Wifi_Ssid>  "))
        assertEquals("NAS_REMOTE_DIR", AutomationSetupRules.normalizeParamKey(" nas_remote_dir "))
        assertEquals("BAD-KEY", AutomationSetupRules.normalizeParamKey("<bad-key>"))
        assertEquals("<", AutomationSetupRules.normalizeParamKey("<"))
        assertEquals("", AutomationSetupRules.normalizeParamKey("   "))
    }

    @Test
    fun validateParamValueBoundariesAndForbiddenChars() {
        assertNull(AutomationSetupRules.validateParamValue(""))
        assertNull(AutomationSetupRules.validateParamValue("   "))
        assertNull(AutomationSetupRules.validateParamValue("a".repeat(400)))
        assertNull(AutomationSetupRules.validateParamValue(" " + "a".repeat(400) + " "))
        assertEquals("too_long", AutomationSetupRules.validateParamValue("a".repeat(401)))
        for (ch in listOf("<", ">", "'", "\"", "\\", "`", "$", "\n", "\t", "\r", "\u0001", "\u007f")) {
            assertEquals("bad_chars", AutomationSetupRules.validateParamValue("a${ch}b"))
        }
        assertNull(AutomationSetupRules.validateParamValue("My Wifi /volume1/backup 2026-11-01 08:00"))
    }

    @Test
    fun validateParamsRejectsUnknownKey() {
        val res = AutomationSetupRules.validateParams(tpl("wifi_home_backup"), mapOf("NOPE" to "x"))
        assertFalse(res.ok)
        assertEquals(listOf(AutomationSetupRules.ParamError("NOPE", "unknown_key")), res.errors)
    }

    @Test
    fun validateParamsRejectsRuntimeKey() {
        val res = AutomationSetupRules.validateParams(tpl("charger_night_backup"), mapOf("CRON_TASK_ID" to "123"))
        assertFalse(res.ok)
        assertEquals(listOf(AutomationSetupRules.ParamError("CRON_TASK_ID", "runtime_key")), res.errors)
        // 运行时键在其他模板里同样是 runtime_key（先于 unknown_key）
        val wifi = AutomationSetupRules.validateParams(tpl("wifi_home_backup"), mapOf("CRON_TASK_ID" to "1"))
        assertEquals(listOf(AutomationSetupRules.ParamError("CRON_TASK_ID", "runtime_key")), wifi.errors)
    }

    @Test
    fun validateParamsRejectsBadKeyFormat() {
        val res = AutomationSetupRules.validateParams(tpl("wifi_home_backup"), mapOf("bad-key" to "x"))
        assertFalse(res.ok)
        assertEquals(listOf(AutomationSetupRules.ParamError("BAD-KEY", "bad_key_format")), res.errors)
        val leadingDigit = AutomationSetupRules.validateParams(tpl("wifi_home_backup"), mapOf("1ABC" to "x"))
        assertEquals("bad_key_format", leadingDigit.errors.single().code)
    }

    @Test
    fun validateParamsReportsValueErrors() {
        val wifi = tpl("wifi_home_backup")
        val long = AutomationSetupRules.validateParams(wifi, mapOf("HOME_WIFI_SSID" to "x".repeat(401)))
        assertEquals(listOf(AutomationSetupRules.ParamError("HOME_WIFI_SSID", "too_long")), long.errors)
        val chars = AutomationSetupRules.validateParams(wifi, mapOf("HOME_WIFI_SSID" to "it's"))
        assertEquals(listOf(AutomationSetupRules.ParamError("HOME_WIFI_SSID", "bad_chars")), chars.errors)
        val mixed = AutomationSetupRules.validateParams(
            wifi,
            mapOf("HOME_WIFI_SSID" to "ok", "UNKNOWN_KEY" to "x")
        )
        assertFalse(mixed.ok)
        assertEquals(mapOf("HOME_WIFI_SSID" to "ok"), mixed.normalized)
        assertEquals(listOf("UNKNOWN_KEY"), mixed.errors.map { it.key })
    }

    @Test
    fun validateParamsEmptyValueMeansDeleteAndNormalizesKey() {
        val res = AutomationSetupRules.validateParams(
            tpl("wifi_home_backup"),
            mapOf("<home_wifi_ssid>" to "  HomeWifi  ", "NAS_REMOTE_DIR" to "   ")
        )
        assertTrue(res.ok)
        assertEquals(mapOf("HOME_WIFI_SSID" to "HomeWifi", "NAS_REMOTE_DIR" to ""), res.normalized)
    }

    // ---- config codec ----

    @Test
    fun parseAutomationConfigToleratesDefaultsAndCorruption() {
        assertEquals(
            AutomationSetupRules.AutomationConfig(false, emptyMap(), 0L),
            AutomationSetupRules.parseAutomationConfig(null)
        )
        assertEquals(
            AutomationSetupRules.AutomationConfig(false, emptyMap(), 0L),
            AutomationSetupRules.parseAutomationConfig("")
        )
        for (bad in listOf("{not json", "[]", "\"str\"", "null")) {
            assertEquals(
                "corrupt: $bad",
                AutomationSetupRules.AutomationConfig(false, emptyMap(), 0L),
                AutomationSetupRules.parseAutomationConfig(bad)
            )
        }
        val partial = AutomationSetupRules.parseAutomationConfig(
            """{"enabled":"yes","params":{"A":1,"B":"ok"},"updatedAt":-5}"""
        )
        assertEquals(AutomationSetupRules.AutomationConfig(false, mapOf("B" to "ok"), 0L), partial)
    }

    @Test
    fun encodeAndParseConfigRoundTrip() {
        val cfg = AutomationSetupRules.AutomationConfig(
            enabled = true,
            params = linkedMapOf("HOME_WIFI_SSID" to "HomeWifi"),
            updatedAt = 1234L
        )
        val encoded = AutomationSetupRules.encodeAutomationConfig(cfg)
        assertEquals(
            """{"enabled":true,"params":{"HOME_WIFI_SSID":"HomeWifi"},"updatedAt":1234}""",
            encoded
        )
        assertEquals(cfg, AutomationSetupRules.parseAutomationConfig(encoded))
    }

    // ---- apply ----

    @Test
    fun applyReplacesArgsJsonAndKeepsNotesAndPending() {
        val wifi = tpl("wifi_home_backup")
        val originalArgs = wifi.steps.map { it.args }
        val applied = AutomationSetupRules.applyAutomationParams(
            wifi,
            mapOf("HOME_WIFI_SSID" to "HomeWifi", "NAS_REMOTE_DIR" to "/volume1/backup"),
            "en"
        )
        assertNull(applied.error)
        assertEquals(
            listOf("LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "SSH_SESSION_NICKNAME", "SSH_CREDENTIAL_NICKNAME"),
            applied.missing
        )
        assertTrue(applied.runtime.isEmpty())
        assertEquals(wifi.steps.size, applied.steps.size)

        val first = applied.steps.first()
        assertEquals("sys_triggers_on", first.tool)
        assertEquals("""{"wifi_ssid":"HomeWifi"}""", first.args)
        assertTrue(first.pending.isEmpty())

        val script = applied.steps.first { it.tool == "script_save" }
        assertTrue(script.args.contains("/volume1/backup"))
        assertFalse(script.args.contains("<NAS_REMOTE_DIR>"))
        assertTrue(script.args.contains("<LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH>"))
        assertEquals(
            listOf("LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "SSH_SESSION_NICKNAME"),
            script.pending
        )
        val connect = applied.steps.first { it.tool == "ssh_connect" }
        assertEquals(
            """{"credential":"<SSH_CREDENTIAL_NICKNAME>","nickname":"<SSH_SESSION_NICKNAME>"}""",
            connect.args
        )
        assertEquals(listOf("SSH_CREDENTIAL_NICKNAME", "SSH_SESSION_NICKNAME"), connect.pending)

        // notes 未被替换/修改，原模板 args 不变
        assertTrue(wifi.steps.first().note.toString().contains("<HOME_WIFI_SSID>"))
        assertEquals(originalArgs, wifi.steps.map { it.args })
    }

    @Test
    fun applyNoParamsTemplateKeepsArgsByteIdentical() {
        val photo = tpl("new_photo_archive")
        val applied = AutomationSetupRules.applyAutomationParams(photo, emptyMap(), "en")
        assertNull(applied.error)
        assertTrue(applied.missing.isEmpty())
        assertTrue(applied.runtime.isEmpty())
        assertEquals(photo.steps.map { it.args }, applied.steps.map { it.args })
        assertTrue(applied.steps.all { it.pending.isEmpty() })
    }

    @Test
    fun applyKeepsRuntimePlaceholderInPending() {
        val charger = tpl("charger_night_backup")
        val applied = AutomationSetupRules.applyAutomationParams(charger, emptyMap(), "en")
        assertNull(applied.error)
        assertEquals(listOf("CRON_TASK_ID"), applied.runtime)
        val runNow = applied.steps.first { it.tool == "cron_run_now" }
        assertEquals("""{"id":"<CRON_TASK_ID>"}""", runNow.args)
        assertEquals(listOf("CRON_TASK_ID"), runNow.pending)
    }

    @Test
    fun applyReturnsErrorWhenReplacedArgsIsNotJsonObject() {
        val bad = AutomationTemplate(
            id = "bad",
            category = "test",
            title = null,
            summary = null,
            triggerType = "sys_event",
            triggerDetail = null,
            steps = listOf(AutomationTemplateStep("x", """{"x":<HOME_WIFI_SSID>}""", null)),
            tools = listOf("x"),
            permissions = emptyList(),
            requiresNotes = null,
            runtime = "semi_auto",
            boundary = null
        )
        val res = AutomationSetupRules.applyAutomationParams(bad, mapOf("HOME_WIFI_SSID" to "abc"), "en")
        assertNotNull(res.error)
        assertTrue(res.error!!.contains("not a valid JSON object"))
        val zh = AutomationSetupRules.applyAutomationParams(bad, mapOf("HOME_WIFI_SSID" to "abc"), "zh")
        assertTrue(zh.error!!.contains("不是合法 JSON 对象"))
        // 禁用字符不走 JSON 解析路径：在替换前就被 sanitizeFilledParams 拦下（必修④）。
        val quoted = bad.copy(steps = listOf(AutomationTemplateStep("x", """{"x":"<HOME_WIFI_SSID>"}""", null)))
        val forbidden = AutomationSetupRules.applyAutomationParams(quoted, mapOf("HOME_WIFI_SSID" to "a\"b"), "en")
        assertNotNull(forbidden.error)
        assertTrue(forbidden.error!!.contains("stored value for <HOME_WIFI_SSID> is invalid (bad_chars)"))
    }

    // ---- tool metadata ----

    @Test
    fun toolMetadataAndSchema() {
        val tool = tool()
        assertEquals("automation_template_config", tool.name)
        assertFalse(tool.destructive)
        val props = tool.parameters.jsonObject["properties"]!!.jsonObject.keys
        assertEquals(setOf("action", "id", "params_json", "enabled", "lang"), props)
        assertTrue(tool.description.contains("automation_templates"))
        assertTrue(tool.description.contains("不会自动执行"))
        assertTrue(tool.description.contains("automation_templates"))
        assertTrue(tool.description.contains("密码"))
        assertTrue(tool.description.contains("CRON_TASK_ID"))
        assertTrue(tool.description.contains("never executes templates"))
        assertTrue(tool.description.contains("params_json"))
    }

    // ---- tool end-to-end ----

    @Test
    fun listInitialAllDisabledAndCounts() {
        val res = exec(tool(), strArgs("action" to "list", "lang" to "en"))
        val root = parseObj(res)
        assertEquals(4, root.int("count"))
        val templates = root.arr("templates").map { it.jsonObject }
        assertEquals(expectedIds, templates.map { it.str("id") })
        for (item in templates) {
            assertFalse(item.bool("enabled"))
            assertEquals(0, item.int("filled"))
            assertEquals(0L, item.long("updatedAt"))
            assertEquals(0, item.obj("params").size)
        }
        val wifi = templates.first()
        assertEquals(5, wifi.int("editable"))
        assertEquals(
            listOf(
                "HOME_WIFI_SSID",
                "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
                "NAS_REMOTE_DIR",
                "SSH_SESSION_NICKNAME",
                "SSH_CREDENTIAL_NICKNAME"
            ),
            wifi.arr("missing").strings()
        )
        val photo = templates.first { it.str("id") == "new_photo_archive" }
        assertEquals(0, photo.int("editable"))
        assertTrue(photo.arr("missing").isEmpty())
        assertTrue(root.str("note").contains("automation_templates"))
        assertTrue(root.str("note").contains("never executes templates automatically"))
    }

    @Test
    fun setValidParamsPersistsAndGetMatches() {
        val res = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to " WiFi_Home_Backup ",
                "params_json" to """{"<home_wifi_ssid>":" HomeWifi ","NAS_REMOTE_DIR":"/volume1/backup"}""",
                "lang" to "en"
            )
        )
        val saved = parseObj(res)
        assertEquals("wifi_home_backup", saved.str("id"))
        assertEquals("saved", saved.str("status"))
        assertFalse(saved.bool("enabled"))
        assertEquals(fixedNow, saved.long("updatedAt"))
        assertEquals(
            mapOf("HOME_WIFI_SSID" to "HomeWifi", "NAS_REMOTE_DIR" to "/volume1/backup"),
            saved.obj("params").mapValues { it.value.jsonPrimitive.content }
        )
        assertEquals(
            listOf("LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "SSH_SESSION_NICKNAME", "SSH_CREDENTIAL_NICKNAME"),
            saved.arr("missing").strings()
        )
        assertEquals(
            listOf("LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "SSH_SESSION_NICKNAME", "SSH_CREDENTIAL_NICKNAME"),
            saved.arr("pending").strings()
        )

        val stored = storedConfig("wifi_home_backup")
        assertNotNull(stored)
        assertEquals(fixedNow, stored!!.long("updatedAt"))
        assertEquals(
            mapOf("HOME_WIFI_SSID" to "HomeWifi", "NAS_REMOTE_DIR" to "/volume1/backup"),
            stored.obj("params").mapValues { it.value.jsonPrimitive.content }
        )

        val got = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertEquals(saved.obj("params"), got.obj("params"))
        assertEquals(fixedNow, got.long("updatedAt"))
        assertEquals(5, got.arr("fields").size)
        val field = got.arr("fields").map { it.jsonObject }.first { it.str("key") == "HOME_WIFI_SSID" }
        assertFalse(field.bool("runtime"))
        assertTrue(field.bool("filled"))
        assertEquals("HomeWifi", field.str("value"))
    }

    @Test
    fun setMergesPartialKeysAndDeletesEmptyValues() {
        val t = tool()
        exec(
            t,
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"Old","NAS_REMOTE_DIR":"/volume1/backup"}""",
                "lang" to "en"
            )
        )
        val res = exec(
            tool { 222L },
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"NAS_REMOTE_DIR":"   ","HOME_WIFI_SSID":"New"}""",
                "lang" to "en"
            )
        )
        val saved = parseObj(res)
        assertEquals(mapOf("HOME_WIFI_SSID" to "New"), saved.obj("params").mapValues { it.value.jsonPrimitive.content })
        assertEquals(222L, saved.long("updatedAt"))
        assertFalse(saved.bool("enabled"))

        val withEnabled = exec(
            tool { 333L },
            buildJsonObject {
                put("action", "set")
                put("id", "wifi_home_backup")
                put("params_json", """{"HOME_WIFI_SSID":"Third"}""")
                put("enabled", true)
                put("lang", "en")
            }
        )
        val enabledObj = parseObj(withEnabled)
        assertTrue(enabledObj.bool("enabled"))
        assertEquals(mapOf("HOME_WIFI_SSID" to "Third"), enabledObj.obj("params").mapValues { it.value.jsonPrimitive.content })
        assertEquals(333L, enabledObj.long("updatedAt"))
    }

    @Test
    fun setUnknownKeyRejectsWholeBatchWithoutPartialWrite() {
        val t = tool()
        exec(
            t,
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"Old"}""",
                "lang" to "en"
            )
        )
        val before = storedConfig("wifi_home_backup").toString()
        val res = exec(
            tool { 999L },
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"New","NOPE":"x"}""",
                "lang" to "en"
            )
        )
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("unknown parameter key NOPE"))
        assertTrue(res.contains("available:"))
        assertTrue(res.contains("HOME_WIFI_SSID"))
        assertFalse(cjk.containsMatchIn(res))
        assertEquals(before, storedConfig("wifi_home_backup").toString())
        val got = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertEquals("Old", got.obj("params").str("HOME_WIFI_SSID"))
    }

    @Test
    fun setRejectsRuntimeKeyAndBadValuesAtomicallyWithBilingualMessages() {
        val t = tool()
        exec(
            t,
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"Old"}""",
                "lang" to "en"
            )
        )
        val before = storedConfig("wifi_home_backup").toString()

        val runtimeEn = exec(
            tool { 1L },
            strArgs(
                "action" to "set",
                "id" to "charger_night_backup",
                "params_json" to """{"CRON_TASK_ID":"123"}""",
                "lang" to "en"
            )
        )
        assertTrue(runtimeEn.startsWith("ERROR:"))
        assertTrue(runtimeEn.contains("runtime placeholder"))
        assertFalse(cjk.containsMatchIn(runtimeEn))
        assertNull(storedConfig("charger_night_backup"))

        val runtimeZh = exec(
            tool { 1L },
            strArgs(
                "action" to "set",
                "id" to "charger_night_backup",
                "params_json" to """{"CRON_TASK_ID":"123"}""",
                "lang" to "zh"
            )
        )
        assertTrue(runtimeZh.contains("运行时占位符"))
        assertNull(storedConfig("charger_night_backup"))

        val longEn = exec(
            tool { 2L },
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"${"x".repeat(401)}"}""",
                "lang" to "en"
            )
        )
        assertTrue(longEn.contains("too long"))
        assertFalse(cjk.containsMatchIn(longEn))

        val charsEn = exec(
            tool { 3L },
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"it's"}""",
                "lang" to "en"
            )
        )
        assertTrue(charsEn.contains("forbidden characters"))
        assertFalse(cjk.containsMatchIn(charsEn))

        val charsZh = exec(
            tool { 4L },
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"a\"b"}""",
                "lang" to "zh"
            )
        )
        assertTrue(charsZh.contains("禁用字符"))
        assertEquals(before, storedConfig("wifi_home_backup").toString())
    }

    @Test
    fun enableDisablePersistsAcrossToolInstances() {
        val enabled = parseObj(exec(tool { 555L }, strArgs("action" to "enable", "id" to "meeting_dnd", "lang" to "en")))
        assertTrue(enabled.bool("enabled"))
        assertEquals("enabled", enabled.str("status"))
        assertEquals(555L, enabled.long("updatedAt"))

        // 新实例读取持久化结果
        val got = parseObj(exec(AutomationSetupTool(app), strArgs("action" to "get", "id" to "meeting_dnd", "lang" to "en")))
        assertTrue(got.bool("enabled"))
        assertEquals(555L, got.long("updatedAt"))

        val disabled = parseObj(exec(tool { 666L }, strArgs("action" to "disable", "id" to "meeting_dnd", "lang" to "en")))
        assertFalse(disabled.bool("enabled"))
        assertEquals("disabled", disabled.str("status"))
        assertEquals(666L, disabled.long("updatedAt"))
        assertFalse(storedConfig("meeting_dnd")!!.bool("enabled"))
    }

    @Test
    fun previewReflectsSubstitutionWithoutWritingKv() {
        exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"HomeWifi","NAS_REMOTE_DIR":"/volume1/backup"}""",
                "lang" to "en"
            )
        )
        val before = storedConfig("wifi_home_backup").toString()
        val res = exec(tool { 999L }, strArgs("action" to "preview", "id" to "wifi_home_backup", "lang" to "en"))
        val preview = parseObj(res)
        assertEquals("wifi_home_backup", preview.str("id"))
        assertEquals("Home Wi-Fi auto backup to NAS", preview.str("title"))
        assertFalse(preview.bool("enabled"))
        assertEquals(
            listOf("LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "SSH_SESSION_NICKNAME", "SSH_CREDENTIAL_NICKNAME"),
            preview.arr("missing").strings()
        )
        assertTrue(preview.arr("runtime").isEmpty())
        val steps = preview.arr("steps").map { it.jsonObject }
        assertEquals("sys_triggers_on", steps.first().str("tool"))
        assertEquals("""{"wifi_ssid":"HomeWifi"}""", steps.first().str("args"))
        assertTrue(steps.first().arr("pending").isEmpty())
        val script = steps.first { it.str("tool") == "script_save" }
        assertTrue(script.str("args").contains("/volume1/backup"))
        assertEquals(
            listOf("LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "SSH_SESSION_NICKNAME"),
            script.arr("pending").strings()
        )
        assertTrue(preview.str("note").contains("automation_templates"))
        assertEquals(before, storedConfig("wifi_home_backup").toString())

        val charger = parseObj(exec(tool(), strArgs("action" to "preview", "id" to "charger_night_backup", "lang" to "en")))
        assertEquals(listOf("CRON_TASK_ID"), charger.arr("runtime").strings())
        val runNow = charger.arr("steps").map { it.jsonObject }.first { it.str("tool") == "cron_run_now" }
        assertEquals(listOf("CRON_TASK_ID"), runNow.arr("pending").strings())
        assertEquals("""{"id":"<CRON_TASK_ID>"}""", runNow.str("args"))
    }

    @Test
    fun getChargerListsRuntimeFieldAsUnfilledEmpty() {
        val got = parseObj(exec(tool(), strArgs("action" to "get", "id" to "charger_night_backup", "lang" to "en")))
        val fields = got.arr("fields").map { it.jsonObject }
        assertEquals(
            listOf(
                "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
                "NAS_REMOTE_DIR",
                "SSH_SESSION_NICKNAME",
                "SSH_CREDENTIAL_NICKNAME",
                "CRON_TASK_ID"
            ),
            fields.map { it.str("key") }
        )
        val cron = fields.first { it.str("key") == "CRON_TASK_ID" }
        assertTrue(cron.bool("runtime"))
        assertFalse(cron.bool("filled"))
        assertEquals("", cron.str("value"))
        assertFalse(got.arr("missing").strings().contains("CRON_TASK_ID"))
        assertTrue(got.arr("pending").strings().contains("CRON_TASK_ID"))
    }

    @Test
    fun unknownIdMissingIdAndUnknownActionReturnBilingualErrors() {
        val unknownEn = exec(tool(), strArgs("action" to "get", "id" to "nope", "lang" to "en"))
        assertTrue(unknownEn.startsWith("ERROR:"))
        assertTrue(unknownEn.contains("unknown template id=nope"))
        for (id in expectedIds) assertTrue(unknownEn.contains(id))
        assertFalse(cjk.containsMatchIn(unknownEn))

        val unknownZh = exec(tool(), strArgs("action" to "get", "id" to "nope", "lang" to "zh"))
        assertTrue(unknownZh.contains("未知模板 id=nope"))

        val missingEn = exec(tool(), strArgs("action" to "get", "lang" to "en"))
        assertTrue(missingEn.startsWith("ERROR:"))
        assertTrue(missingEn.contains("requires id"))
        assertFalse(cjk.containsMatchIn(missingEn))

        val missingZh = exec(tool(), strArgs("action" to "get", "lang" to "zh"))
        assertTrue(missingZh.contains("需要 id"))

        val badEn = exec(tool(), strArgs("action" to "remove", "lang" to "en"))
        assertTrue(badEn.startsWith("ERROR:"))
        assertTrue(badEn.contains("must be list/get/set/enable/disable/preview"))
        assertFalse(cjk.containsMatchIn(badEn))

        val badZh = exec(tool(), strArgs("action" to "remove", "lang" to "zh"))
        assertTrue(badZh.contains("只能为 list/get/set/enable/disable/preview"))
    }

    @Test
    fun invalidParamsJsonRejectedWithoutWrites() {
        val badPayloads = listOf(
            "{not json",
            "[]",
            "\"str\"",
            """{"HOME_WIFI_SSID":123}""",
            """{"HOME_WIFI_SSID":true}"""
        )
        for (payload in badPayloads) {
            val res = exec(
                tool(),
                strArgs(
                    "action" to "set",
                    "id" to "wifi_home_backup",
                    "params_json" to payload,
                    "lang" to "en"
                )
            )
            assertTrue("payload=$payload res=$res", res.startsWith("ERROR:"))
            assertFalse("payload=$payload 不应含 CJK：$res", cjk.containsMatchIn(res))
            assertNull(storedConfig("wifi_home_backup"))
        }
        val nonString = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":123}""",
                "lang" to "en"
            )
        )
        assertTrue(nonString.contains("must be strings"))
        val zh = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to "{not json",
                "lang" to "zh"
            )
        )
        assertTrue(zh.contains("params_json"))
    }

    @Test
    fun nonStringParamsJsonRejectedWithoutWriteAndJsonNullTreatedAsAbsent() {
        // 先写入 enabled=true 的既有配置
        exec(
            tool(),
            buildJsonObject {
                put("action", "set")
                put("id", "wifi_home_backup")
                put("params_json", """{"HOME_WIFI_SSID":"Old"}""")
                put("enabled", true)
                put("lang", "en")
            }
        )
        val before = storedConfig("wifi_home_backup")!!
        assertTrue(before.bool("enabled"))

        // params_json 为数字/布尔/数组/对象 → 与 web 一致整批报错，且不写入（不得静默启用/清空）
        for (bad in listOf<kotlinx.serialization.json.JsonElement>(
            JsonPrimitive(123),
            JsonPrimitive(true),
            Json.parseToJsonElement("""["HOME_WIFI_SSID"]"""),
            Json.parseToJsonElement("""{"HOME_WIFI_SSID":"New"}""")
        )) {
            val res = exec(
                tool(),
                buildJsonObject {
                    put("action", "set")
                    put("id", "wifi_home_backup")
                    put("params_json", bad)
                    put("enabled", false)
                    put("lang", "en")
                }
            )
            assertTrue("bad=$bad res=$res", res.startsWith("ERROR:"))
            assertTrue("bad=$bad res=$res", res.contains("params_json must be a JSON object string"))
            val after = storedConfig("wifi_home_backup")!!
            assertEquals(before, after)
        }

        // JSON null 与缺省同义：可正常保存 enabled
        val nullRes = exec(
            tool(),
            buildJsonObject {
                put("action", "set")
                put("id", "wifi_home_backup")
                put("params_json", kotlinx.serialization.json.JsonNull)
                put("enabled", true)
                put("lang", "en")
            }
        )
        val saved = parseObj(nullRes)
        assertTrue(saved.bool("enabled"))
        assertEquals(mapOf("HOME_WIFI_SSID" to "Old"), saved.obj("params").mapValues { it.value.jsonPrimitive.content })
    }

    @Test
    fun unquotedParamsJsonKeyRejectedLikeWebJsonParse() {
        val res = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{HOME_WIFI_SSID:"x"}""",
                "lang" to "en"
            )
        )
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("params_json must be a JSON object string"))
        assertNull(storedConfig("wifi_home_backup"))
    }

    @Test
    fun enabledArgParityStringTrueAcceptedNumberIgnored() {
        val t = tool()
        val strTrue = exec(
            t,
            buildJsonObject {
                put("action", "set")
                put("id", "wifi_home_backup")
                put("params_json", """{"HOME_WIFI_SSID":"A"}""")
                put("enabled", " TRUE ")
                put("lang", "en")
            }
        )
        assertTrue(parseObj(strTrue).bool("enabled"))

        // 数字 1：web 侧 readEnabledArg 忽略 → 保留既有值（true）；Kotlin 须一致（忽略），不得因 true→false 变化
        val numIgnored = exec(
            t,
            buildJsonObject {
                put("action", "set")
                put("id", "wifi_home_backup")
                put("params_json", """{"HOME_WIFI_SSID":"B"}""")
                put("enabled", JsonPrimitive(1))
                put("lang", "en")
            }
        )
        val saved = parseObj(numIgnored)
        assertTrue(saved.bool("enabled"))
        assertEquals("B", saved.obj("params").get("HOME_WIFI_SSID")!!.jsonPrimitive.content)
    }

    @Test
    fun enabledArgTableMatchesWebAndKeepsOldValueOtherwise() {
        fun setEnabled(value: JsonElement?): Boolean {
            val res = exec(
                tool(),
                buildJsonObject {
                    put("action", "set")
                    put("id", "wifi_home_backup")
                    put("params_json", """{"HOME_WIFI_SSID":"A"}""")
                    if (value != null) put("enabled", value)
                    put("lang", "en")
                }
            )
            assertTrue("res=$res", res.startsWith("{"))
            return parseObj(res).bool("enabled")
        }
        // 旧值 false 时数字 1 不得被误转 true
        assertFalse(setEnabled(JsonPrimitive(1)))
        // 字符串 " FALSE "（trim 后）明确为 false
        assertFalse(setEnabled(JsonPrimitive(" FALSE ")))
        // 字符串 "1" 为 true
        assertTrue(setEnabled(JsonPrimitive("1")))
        // 空白字符串 / 数组 / 数字 / JSON null 一律缺省，保留旧值 true
        assertTrue(setEnabled(JsonPrimitive("   ")))
        assertTrue(setEnabled(Json.parseToJsonElement("""["x"]""")))
        assertTrue(setEnabled(JsonPrimitive(0)))
        assertTrue(setEnabled(JsonNull))
        // 布尔 false 明确关
        assertFalse(setEnabled(JsonPrimitive(false)))
    }

    @Test
    fun notePresentInListGetAndPreviewWithHonestBoundary() {
        val zhList = parseObj(exec(tool(), strArgs("action" to "list", "lang" to "zh")))
        assertTrue(zhList.str("note").contains("不会自动执行"))
        assertTrue(zhList.str("note").contains("automation_templates"))
        assertTrue(zhList.str("note").contains("CRON_TASK_ID"))
        val zhGet = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "zh")))
        assertTrue(zhGet.str("note").contains("不会自动执行"))
        val zhPreview = parseObj(exec(tool(), strArgs("action" to "preview", "id" to "wifi_home_backup", "lang" to "zh")))
        assertTrue(zhPreview.str("note").contains("不会自动执行"))

        val enList = parseObj(exec(tool(), strArgs("action" to "list", "lang" to "en")))
        assertTrue(enList.str("note").contains("never executes templates automatically"))
        assertFalse(cjk.containsMatchIn(enList.str("note")))
        val enGet = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertTrue(enGet.str("note").contains("never executes templates automatically"))
        val enPreview = parseObj(exec(tool(), strArgs("action" to "preview", "id" to "wifi_home_backup", "lang" to "en")))
        assertTrue(enPreview.str("note").contains("never executes templates automatically"))
    }

    @Test
    fun defaultLangFollowsUiLanguage() {
        val original = Lang.mode()
        try {
            Lang.setMode(app, "zh")
            val zh = parseObj(exec(tool(), buildJsonObject {}))
            assertTrue(zh.str("note").contains("不会自动执行"))
            Lang.setMode(app, "en")
            val en = parseObj(exec(tool(), buildJsonObject {}))
            assertTrue(en.str("note").contains("never executes templates automatically"))
            assertFalse(cjk.containsMatchIn(en.toString()))
        } finally {
            Lang.setMode(app, original)
        }
    }

    @Test
    fun englishOutputsContainNoCjk() {
        val t = tool()
        val list = exec(t, strArgs("action" to "list", "lang" to "en"))
        assertFalse(cjk.containsMatchIn(list))
        for (id in expectedIds) {
            val get = exec(t, strArgs("action" to "get", "id" to id, "lang" to "en"))
            assertTrue(get.contains("\"id\":\"$id\""))
            assertFalse("$id get en 不应含 CJK", cjk.containsMatchIn(get))
            val preview = exec(t, strArgs("action" to "preview", "id" to id, "lang" to "en"))
            assertFalse("$id preview en 不应含 CJK", cjk.containsMatchIn(preview))
        }
    }

    // ---- R119② 必修修复 ----

    @Test
    fun trimWsMatchesUnicodeWhiteSpaceSetWithoutBom() {
        assertEquals("\uFEFFHome", AutomationSetupRules.trimWs("\uFEFFHome"))
        assertEquals("Home", AutomationSetupRules.trimWs("\u3000Home\u3000"))
        assertEquals("Home", AutomationSetupRules.trimWs("\u00A0Home\u00A0"))
        assertEquals("\uFEFF", AutomationSetupRules.trimWs("\uFEFF"))
        assertEquals("", AutomationSetupRules.trimWs(" \t\u3000\u00A0"))
        assertNull(AutomationSetupRules.validateParamValue("\uFEFF"))
        assertEquals(
            "HOME_WIFI_SSID",
            AutomationSetupRules.normalizeParamKey("\u3000home_wifi_ssid\u3000")
        )
        val bad = AutomationSetupRules.validateParams(
            tpl("wifi_home_backup"),
            mapOf("\uFEFFHOME_WIFI_SSID" to "x")
        )
        assertFalse(bad.ok)
        assertEquals("bad_key_format", bad.errors.single().code)
    }

    @Test
    fun bomOnlyValueIsNonEmptyAndSavesSuccessfully() {
        val payload = buildJsonObject {
            put("HOME_WIFI_SSID", "\uFEFF")
        }.toString()
        val res = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to payload,
                "lang" to "en"
            )
        )
        val saved = parseObj(res)
        assertEquals("saved", saved.str("status"))
        assertEquals("\uFEFF", saved.obj("params").str("HOME_WIFI_SSID"))
        val got = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertEquals("\uFEFF", got.obj("params").str("HOME_WIFI_SSID"))
        assertFalse(got.arr("missing").strings().contains("HOME_WIFI_SSID"))
    }

    @Test
    fun setRejectsProtoPollutionKeyAtomically() {
        val t = tool()
        exec(
            t,
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to """{"HOME_WIFI_SSID":"Old"}""",
                "lang" to "en"
            )
        )
        val before = storedConfig("wifi_home_backup").toString()
        val payload = buildJsonObject {
            put("HOME_WIFI_SSID", "New")
            put("__proto__", "x")
        }.toString()
        val res = exec(
            tool { 2L },
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to payload,
                "lang" to "en"
            )
        )
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("invalid parameter key format"))
        assertFalse(cjk.containsMatchIn(res))
        assertEquals(before, storedConfig("wifi_home_backup").toString())
        val got = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertEquals("Old", got.obj("params").str("HOME_WIFI_SSID"))
    }

    @Test
    fun sanitizeFilledParamsFiltersInvalidAndKeepsValid() {
        val res = AutomationSetupRules.sanitizeFilledParams(
            tpl("wifi_home_backup"),
            mapOf(
                "HOME_WIFI_SSID" to " HomeWifi ",
                "NAS_REMOTE_DIR" to "/bad'dir",
                "SSH_SESSION_NICKNAME" to "   "
            )
        )
        assertEquals(mapOf("HOME_WIFI_SSID" to "HomeWifi"), res.filled)
        assertEquals(listOf(AutomationSetupRules.ParamError("NAS_REMOTE_DIR", "bad_chars")), res.invalid)
    }

    @Test
    fun applyRejectsInvalidStoredValuesWithoutPartialSteps() {
        val res = AutomationSetupRules.applyAutomationParams(
            tpl("wifi_home_backup"),
            mapOf("NAS_REMOTE_DIR" to "/bad'dir"),
            "en"
        )
        assertNotNull(res.error)
        assertTrue(
            res.error!!.contains(
                "stored value for <NAS_REMOTE_DIR> is invalid (bad_chars); please re-save it"
            )
        )
        assertTrue(res.steps.isEmpty())
        assertTrue(res.missing.contains("NAS_REMOTE_DIR"))
        val zh = AutomationSetupRules.applyAutomationParams(
            tpl("wifi_home_backup"),
            mapOf("NAS_REMOTE_DIR" to "/bad'dir"),
            "zh"
        )
        assertTrue(zh.error!!.contains("参数 <NAS_REMOTE_DIR> 的已保存值非法（bad_chars），请重新保存该参数"))
    }

    @Test
    fun storedInvalidParamsAreRejectedInPreviewAndHiddenFromGetUntilRepaired() {
        val raw = """{"enabled":false,"params":{"NAS_REMOTE_DIR":"/bad'dir"},"updatedAt":1}"""
        KvStore(app).set(AutomationSetupRules.NAMESPACE, "wifi_home_backup", JsonPrimitive(raw))

        val previewEn = exec(tool(), strArgs("action" to "preview", "id" to "wifi_home_backup", "lang" to "en"))
        assertTrue(previewEn.startsWith("ERROR:"))
        assertTrue(
            previewEn.contains(
                "stored value for <NAS_REMOTE_DIR> is invalid (bad_chars); please re-save it"
            )
        )
        assertFalse(cjk.containsMatchIn(previewEn))

        val previewZh = exec(tool(), strArgs("action" to "preview", "id" to "wifi_home_backup", "lang" to "zh"))
        assertTrue(previewZh.contains("参数 <NAS_REMOTE_DIR> 的已保存值非法（bad_chars），请重新保存该参数"))

        val got = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertFalse(got.obj("params").containsKey("NAS_REMOTE_DIR"))
        assertTrue(got.arr("missing").strings().contains("NAS_REMOTE_DIR"))
        val invalid = got.arr("invalidParams").map { it.jsonObject }
        assertEquals(1, invalid.size)
        assertEquals("NAS_REMOTE_DIR", invalid.first().str("key"))
        assertEquals("bad_chars", invalid.first().str("code"))

        val list = parseObj(exec(tool(), strArgs("action" to "list", "lang" to "en")))
        val wifi = list.arr("templates").map { it.jsonObject }.first { it.str("id") == "wifi_home_backup" }
        assertEquals(0, wifi.int("filled"))
        assertFalse(wifi.obj("params").containsKey("NAS_REMOTE_DIR"))
        assertTrue(wifi.arr("missing").strings().contains("NAS_REMOTE_DIR"))
        val listedInvalid = wifi.arr("invalidParams").map { it.jsonObject }
        assertEquals("NAS_REMOTE_DIR", listedInvalid.first().str("key"))
        assertEquals("bad_chars", listedInvalid.first().str("code"))

        val repaired = parseObj(
            exec(
                tool { 2L },
                strArgs(
                    "action" to "set",
                    "id" to "wifi_home_backup",
                    "params_json" to """{"NAS_REMOTE_DIR":"/volume1/backup"}""",
                    "lang" to "en"
                )
            )
        )
        assertEquals("/volume1/backup", repaired.obj("params").str("NAS_REMOTE_DIR"))
        assertTrue(repaired.arr("invalidParams").isEmpty())

        KvStore(app).set(AutomationSetupRules.NAMESPACE, "wifi_home_backup", JsonPrimitive(raw))
        val deleted = parseObj(
            exec(
                tool { 3L },
                strArgs(
                    "action" to "set",
                    "id" to "wifi_home_backup",
                    "params_json" to """{"NAS_REMOTE_DIR":""}""",
                    "lang" to "en"
                )
            )
        )
        assertFalse(deleted.obj("params").containsKey("NAS_REMOTE_DIR"))
        assertTrue(deleted.arr("invalidParams").isEmpty())
        val gotAfter = parseObj(exec(tool(), strArgs("action" to "get", "id" to "wifi_home_backup", "lang" to "en")))
        assertTrue(gotAfter.arr("missing").strings().contains("NAS_REMOTE_DIR"))
        assertTrue(gotAfter.arr("invalidParams").isEmpty())
    }

    // ---- 二轮必修: 显式 trimWs 统一空白语义（U+001C / U+0085） ----

    @Test
    fun whitespaceOnlyControlCharParamsJsonIsRejectedNotTreatedAsMissing() {
        // Kotlin strArg 的 isNotBlank 曾把仅含 U+001C 的 params_json 当缺省；web 侧则 trimWs 后非空 → 报错。
        val res = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to "\u001C",
                "lang" to "en"
            )
        )
        assertTrue(res.startsWith("ERROR:"))
        assertTrue(res.contains("params_json"))
        assertNull(storedConfig("wifi_home_backup"))

        val zh = exec(
            tool(),
            strArgs(
                "action" to "set",
                "id" to "wifi_home_backup",
                "params_json" to "\u001C",
                "lang" to "zh"
            )
        )
        assertTrue(zh.contains("params_json 必须是 JSON 对象字符串"))
    }

    @Test
    fun actionAndIdTrimExplicitUnicodeWhitespaceInBothTools() {
        val templatesTool = AutomationTemplatesTool(app)
        val list = runBlocking {
            templatesTool.execute(strArgs("action" to "\u0085LIST\u0085", "lang" to "en"))
        }
        assertFalse(list.startsWith("ERROR:"))
        assertTrue(list.contains("wifi_home_backup"))
        val detail = runBlocking {
            templatesTool.execute(
                strArgs("action" to "\u0085detail\u0085", "id" to "\u0085wifi_home_backup\u0085", "lang" to "en")
            )
        }
        assertFalse(detail.startsWith("ERROR:"))
        assertTrue(detail.contains("wifi_home_backup"))
        // U+001C 不在显式 White_Space 集合内：不能被 trim 成合法 action（与 web 一致报错）。
        val ctrl = runBlocking {
            templatesTool.execute(strArgs("action" to "\u001Clist\u001C", "lang" to "en"))
        }
        assertTrue(ctrl.startsWith("ERROR:"))

        val setupList = exec(tool(), strArgs("action" to "\u0085LIST\u0085", "lang" to "en"))
        assertFalse(setupList.startsWith("ERROR:"))
        val setupCtrl = exec(tool(), strArgs("action" to "\u001Clist\u001C", "lang" to "en"))
        assertTrue(setupCtrl.startsWith("ERROR:"))
        val setupDetail = exec(
            tool(),
            strArgs("action" to "get", "id" to "\u0085wifi_home_backup\u0085", "lang" to "en")
        )
        assertFalse(setupDetail.startsWith("ERROR:"))
        assertTrue(setupDetail.contains("\"id\":\"wifi_home_backup\""))
    }
}
