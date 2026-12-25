package com.dc.andagent.tools

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * R151: 对话内切换大模型（model hot-switch）纯 JVM 测试。
 * 覆盖 ModelProfilesCodec（解析/校验/掩码/选择/自动备份）、ModelProfileStore
 * （secure/model_profiles 加密落盘 roundtrip）与 ModelSwitchTool 全流程；
 * 所有工具输出断言不含 apiKey。
 */
class ModelSwitchTest {

    private val keyA = "sk-test-key-alpha-0001"
    private val keyB = "sk-test-key-bravo-0002"

    private fun profile(nick: String, model: String, url: String, key: String = keyA) =
        ModelProfile(nick, model, url, key)

    private val glm = profile("glm", "glm-4.7", "https://api.z.ai/api/paas/v4", keyA)
    private val deepseek = profile("ds", "deepseek-v4.1-flash", "https://api.deepseek.com/v1", keyB)

    /* ---------------------------- codec ---------------------------- */

    @Test fun parseProfilesToleratesGarbage() {
        assertTrue(ModelProfilesCodec.parseProfiles(null).isEmpty())
        assertTrue(ModelProfilesCodec.parseProfiles("").isEmpty())
        assertTrue(ModelProfilesCodec.parseProfiles("not json").isEmpty())
        assertTrue(ModelProfilesCodec.parseProfiles("{\"a\":1}").isEmpty())
        assertTrue(ModelProfilesCodec.parseProfiles("\"str\"").isEmpty())
    }

    @Test fun parseProfilesSkipsBadEntriesAndDedupesNicknames() {
        val raw = """
            {"profiles":[
              {"nickname":"glm","model":"glm-4.7","baseUrl":"https://api.z.ai/api/paas/v4/","apiKey":"$keyA"},
              {"nickname":"GLM","model":"other","baseUrl":"https://other.example.com","apiKey":"$keyB"},
              {"nickname":"no-model","baseUrl":"https://x.example.com","apiKey":"$keyB"},
              {"nickname":"bad-url","model":"m","baseUrl":"ftp://x.example.com","apiKey":"$keyB"},
              {"nickname":"userinfo","model":"m","baseUrl":"https://u:p@x.example.com","apiKey":"$keyB"},
              {"nickname":"no-key","model":"m","baseUrl":"https://x.example.com","apiKey":"  "},
              {"nickname":"ctrl\u0001","model":"m","baseUrl":"https://x.example.com","apiKey":"$keyB"},
              {"nickname":"slash/name","model":"m","baseUrl":"https://x.example.com","apiKey":"$keyB"},
              {"nickname":"long-model","model":"${"m".repeat(130)}","baseUrl":"https://x.example.com","apiKey":"$keyB"},
              "garbage",
              {"nickname":"ds","model":"deepseek-v4.1-flash","baseUrl":"https://api.deepseek.com/v1","apiKey":"$keyB"}
            ]}
        """.trimIndent()
        val list = ModelProfilesCodec.parseProfiles(raw)
        assertEquals(listOf("glm", "ds"), list.map { it.nickname })
        // 尾部 `/` 归一去重后仍是原 key
        assertEquals("https://api.z.ai/api/paas/v4", list[0].baseUrl)
        assertEquals(keyA, list[0].apiKey)
    }

    @Test fun parseProfilesDropsNonStringFields() {
        // 与 TS parseProfiles（typeof !== "string" 即判损坏）对齐：数字/布尔字段不得被宽松转成字符串。
        val raw = """
            [
              {"nickname":123,"model":"m","baseUrl":"https://a.example.com","apiKey":"$keyA"},
              {"nickname":"bool-model","model":true,"baseUrl":"https://a.example.com","apiKey":"$keyA"},
              {"nickname":"num-url","model":"m","baseUrl":42,"apiKey":"$keyA"},
              {"nickname":"num-key","model":"m","baseUrl":"https://a.example.com","apiKey":123456},
              {"nickname":"ok","model":"m","baseUrl":"https://a.example.com","apiKey":"$keyA"}
            ]
        """.trimIndent()
        val list = ModelProfilesCodec.parseProfiles(raw)
        assertEquals(listOf("ok"), list.map { it.nickname })
    }

    @Test fun withLockRunsAfterSaveInsideTheSameCriticalSection() {
        val prefs = FakePrefs()
        val store = ModelProfileStore(KvStore(prefs, FakeCipher))
        var listSeenInAfterSave: List<String>? = null
        store.withLock { profiles ->
            ModelProfileStore.LockOutcome(listOf(glm), Unit) {
                // afterSave 执行时备份必须已经落盘（同一临界区、先 saveAll 后回调）
                listSeenInAfterSave = ModelProfileStore(KvStore(prefs, FakeCipher)).list().map { it.nickname }
            }
        }
        assertEquals(listOf("glm"), listSeenInAfterSave)
        assertEquals(listOf("glm"), store.list().map { it.nickname })
    }

    @Test fun parseProfilesCapsAtTwenty() {
        val items = (1..30).joinToString(",") {
            "{\"nickname\":\"p$it\",\"model\":\"m$it\",\"baseUrl\":\"https://h$it.example.com\",\"apiKey\":\"$keyA\"}"
        }
        val list = ModelProfilesCodec.parseProfiles("[$items]")
        assertEquals(ModelProfilesCodec.MAX_PROFILES, list.size)
        // 顶层对象 {profiles:[...]} 同样受 20 上限
        val wrapped = ModelProfilesCodec.parseProfiles("{\"profiles\":[$items]}")
        assertEquals(ModelProfilesCodec.MAX_PROFILES, wrapped.size)
    }

    @Test fun normalizationRejectsBadInputs() {
        assertNull(ModelProfilesCodec.normalizeNickname(""))
        assertNull(ModelProfilesCodec.normalizeNickname("  "))
        assertNull(ModelProfilesCodec.normalizeNickname("a/b"))
        assertNull(ModelProfilesCodec.normalizeNickname("a\nb"))
        assertNull(ModelProfilesCodec.normalizeNickname("n".repeat(33)))
        assertEquals("glm", ModelProfilesCodec.normalizeNickname("  glm  "))

        assertNull(ModelProfilesCodec.normalizeModel(""))
        assertNull(ModelProfilesCodec.normalizeModel("m".repeat(121)))
        assertEquals("glm-4.7", ModelProfilesCodec.normalizeModel(" glm-4.7 "))

        assertNull(ModelProfilesCodec.normalizeBaseUrl(""))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("ftp://host"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https://user:pass@host"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https:///nohost"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https:host"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https://host\\path"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https://@host"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https://host:0"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https://host:99999"))
        assertNull(ModelProfilesCodec.normalizeBaseUrl("https://host/path with space"))
        assertEquals("https://api.x.com/v1", ModelProfilesCodec.normalizeBaseUrl("https://api.x.com/v1/"))
        assertEquals("https://api.x.com:8443/v1", ModelProfilesCodec.normalizeBaseUrl("https://api.x.com:8443/v1/"))

        assertFalse(ModelProfilesCodec.isValidApiKey(""))
        assertFalse(ModelProfilesCodec.isValidApiKey("has space"))
        assertFalse(ModelProfilesCodec.isValidApiKey("k".repeat(513)))
        assertTrue(ModelProfilesCodec.isValidApiKey(keyA))
    }

    @Test fun upsertSemantics() {
        val base = listOf(glm)
        // 新档案必须带 key
        assertEquals(base, ModelProfilesCodec.upsert(base, profile("new", "m", "https://h.example.com", "")))
        // 新档案带 key → 追加
        val added = ModelProfilesCodec.upsert(base, deepseek)
        assertEquals(listOf("glm", "ds"), added.map { it.nickname })
        // 同键（大小写不敏感）覆盖；空 key 沿用旧 key
        val updated = ModelProfilesCodec.upsert(added, ModelProfile("GLM", "glm-5", "https://api.z.ai/api/paas/v4", ""))
        assertEquals(2, updated.size)
        val g = updated.first { it.nickname.lowercase() == "glm" }
        assertEquals("glm-5", g.model)
        assertEquals(keyA, g.apiKey)
        // 同键覆盖时新 key 生效
        val rekeyed = ModelProfilesCodec.upsert(updated, ModelProfile("glm", "glm-5", "https://api.z.ai/api/paas/v4", keyB))
        assertEquals(keyB, rekeyed.first { it.nickname.lowercase() == "glm" }.apiKey)
        // 非法条目不写入
        assertEquals(added, ModelProfilesCodec.upsert(added, ModelProfile("bad/name", "m", "https://h.example.com", keyA)))
    }

    @Test fun removeIsCaseInsensitive() {
        val list = ModelProfilesCodec.remove(listOf(glm, deepseek), "GLM")
        assertEquals(listOf("ds"), list.map { it.nickname })
        assertEquals(2, ModelProfilesCodec.remove(listOf(glm, deepseek), "nope").size)
    }

    @Test fun maskBaseUrlNeverLeaksSensitiveParts() {
        assertEquals("https://api.deepseek.com/**", ModelProfilesCodec.maskBaseUrl("https://api.deepseek.com/v1/chat?key=secret#frag"))
        assertEquals("https://api.z.ai:8443/**", ModelProfilesCodec.maskBaseUrl("https://api.z.ai:8443/api/paas/v4"))
        // userinfo 被丢弃（只出 scheme://host/**），绝不原样回显用户名/口令
        assertEquals("https://api.x.com/**", ModelProfilesCodec.maskBaseUrl("https://user:pass@api.x.com/v1"))
        assertEquals("http://api.x.com/**", ModelProfilesCodec.maskBaseUrl("http://user:pass@api.x.com/v1"))
        val masked = ModelProfilesCodec.maskBaseUrl("https://user:pass@api.x.com/v1?token=abc")
        assertFalse(masked.contains("pass"))
        assertFalse(masked.contains("user"))
        assertFalse(masked.contains("token"))
        assertFalse(masked.contains("/v1"))
        assertEquals("**", ModelProfilesCodec.maskBaseUrl("not a url"))
        assertEquals("**", ModelProfilesCodec.maskBaseUrl("ftp://host"))
        assertEquals("", ModelProfilesCodec.maskBaseUrl(""))
        // 默认端口不显示、host 统一小写——与 TS `new URL` 同口径
        assertEquals("https://api.z.ai/**", ModelProfilesCodec.maskBaseUrl("https://api.z.ai:443/v1"))
        assertEquals("http://api.z.ai/**", ModelProfilesCodec.maskBaseUrl("http://api.z.ai:80/v1"))
        assertEquals("https://api.z.ai/**", ModelProfilesCodec.maskBaseUrl("https://API.Z.AI/v1"))
    }

    @Test fun selectPrefersNicknameThenModelId() {
        val list = listOf(glm, deepseek)
        val byNick = ModelProfilesCodec.select(list, "GLM")
        assertTrue(byNick is ModelProfileSelection.Found)
        assertEquals("glm", (byNick as ModelProfileSelection.Found).profile.nickname)

        val byModel = ModelProfilesCodec.select(list, "deepseek-v4.1-flash")
        assertTrue(byModel is ModelProfileSelection.Found)
        assertEquals("ds", (byModel as ModelProfileSelection.Found).profile.nickname)

        assertTrue(ModelProfilesCodec.select(list, "nope") is ModelProfileSelection.NotFound)
        assertTrue(ModelProfilesCodec.select(list, "  ") is ModelProfileSelection.NotFound)
        assertTrue(ModelProfilesCodec.select(emptyList(), "glm") is ModelProfileSelection.NotFound)

        val dupModels = list + profile("glm2", "glm-4.7", "https://b.example.com")
        val amb = ModelProfilesCodec.select(dupModels, "glm-4.7")
        assertTrue(amb is ModelProfileSelection.Ambiguous)
        assertEquals(listOf("glm", "glm2"), (amb as ModelProfileSelection.Ambiguous).nicknames)
    }

    @Test fun activeNicknameMatchesTriple() {
        val list = listOf(glm, deepseek)
        assertEquals("glm", ModelProfilesCodec.activeNickname(list, glm))
        assertEquals("glm", ModelProfilesCodec.activeNickname(list, ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4/", keyA)))
        // 同 model+baseUrl 但 key 不同 → 不算命中
        assertNull(ModelProfilesCodec.activeNickname(list, ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", keyB)))
        // 当前未存 key 时按 model+baseUrl 命中
        assertEquals("glm", ModelProfilesCodec.activeNickname(list, ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", "")))
        // 当前配置为空 → null
        assertNull(ModelProfilesCodec.activeNickname(list, ModelProfile("", "", "", "")))
    }

    @Test fun previousNicknameSanitizesAndAvoidsCollisions() {
        assertEquals("prev-glm-4.7", ModelProfilesCodec.previousNickname(emptyList(), "glm-4.7"))
        assertEquals("prev-org-model", ModelProfilesCodec.previousNickname(emptyList(), "org/model"))
        assertNull(ModelProfilesCodec.previousNickname(emptyList(), "   "))
        val taken = listOf(profile("prev-glm", "x", "https://h.example.com"))
        assertEquals("prev-glm-2", ModelProfilesCodec.previousNickname(taken, "glm"))
        val taken2 = taken + profile("prev-glm-2", "x", "https://h.example.com")
        assertEquals("prev-glm-3", ModelProfilesCodec.previousNickname(taken2, "glm"))
        val long = ModelProfilesCodec.previousNickname(emptyList(), "m".repeat(80))!!
        assertTrue(long.length <= ModelProfilesCodec.MAX_NICKNAME)
        assertTrue(long.startsWith("prev-"))
    }

    @Test fun shouldBackupCurrentOnlyWhenUnstored() {
        assertFalse(ModelProfilesCodec.shouldBackupCurrent(listOf(glm), glm))
        assertTrue(ModelProfilesCodec.shouldBackupCurrent(listOf(glm), deepseek))
        assertFalse(ModelProfilesCodec.shouldBackupCurrent(listOf(glm), ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", "")))
        assertFalse(ModelProfilesCodec.shouldBackupCurrent(listOf(glm), ModelProfile("", "", "", "")))
    }

    @Test fun jsonRoundTrip() {
        val list = listOf(glm, deepseek)
        val json = ModelProfilesCodec.toJson(list)
        assertEquals(list, ModelProfilesCodec.parseProfiles(json))
        assertTrue(ModelProfilesCodec.PRESETS.any { it.first == "deepseek-v4.1-flash" })
        // presets 不含端点/密钥
        for ((_, note) in ModelProfilesCodec.PRESETS) {
            assertFalse(note.contains("sk-"))
            assertFalse(note.contains("http://"))
            assertFalse(note.contains("https://"))
        }
    }

    /* ---------------------------- store ---------------------------- */

    private class FakePrefs : SharedPreferences {
        val values = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(values)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class FakeEditor(private val values: MutableMap<String, Any?>) : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removals = linkedSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor =
            apply { pending[key!!] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
            apply { pending[key!!] = values }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun remove(key: String?): SharedPreferences.Editor = apply { removals += key!! }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clearAll) values.clear()
            removals.forEach { values.remove(it) }
            values.putAll(pending)
        }
    }

    /** 可逆假加密器；`enc1:` 前缀由 KvStore 追加。 */
    private object FakeCipher : KvCipher {
        override fun encrypt(plaintext: String): String =
            "iv:" + Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

        override fun decrypt(payload: String): String? =
            runCatching { String(Base64.getDecoder().decode(payload.removePrefix("iv:")), Charsets.UTF_8) }.getOrNull()
    }

    private object BrokenCipher : KvCipher {
        override fun encrypt(plaintext: String): String = throw IllegalStateException("keystore unavailable")
        override fun decrypt(payload: String): String? = null
    }

    /**
     * 读得动、写不进：KvStore 对 secure 条目解密失败一律按「不存在」处理（never crash），
     * 所以「读路径失败」在真实实现里不报错；store_error 只能由写路径触发（Keystore 加密失败）。
     * 本 fake 用 FakeCipher 解密既有密文，encrypt 抛异常模拟写失败。
     */
    private object WriteFailCipher : KvCipher {
        override fun encrypt(plaintext: String): String = throw IllegalStateException("keystore unavailable")
        override fun decrypt(payload: String): String? = FakeCipher.decrypt(payload)
    }

    private class FakeSettings(var current: ModelProfile) : ModelSettingsPort {
        val applied = mutableListOf<Triple<String, String, String>>()
        override fun current(): ModelProfile = current
        override fun apply(model: String, baseUrl: String, apiKey: String) {
            applied += Triple(model, baseUrl, apiKey)
            current = ModelProfile("", model, baseUrl, apiKey)
        }
    }

    private fun tool(
        prefs: FakePrefs = FakePrefs(),
        cipher: KvCipher = FakeCipher,
        settings: FakeSettings,
    ): ModelSwitchTool = ModelSwitchTool(
        ModelProfileStore(KvStore(prefs, cipher)),
        settings,
        ModelSwitchTool.TOOL_NAME,
    )

    @Test fun storeRoundTripIsEncryptedAtRest() {
        val prefs = FakePrefs()
        val store = ModelProfileStore(KvStore(prefs, FakeCipher))
        assertTrue(store.list().isEmpty())
        store.saveAll(listOf(glm, deepseek))
        assertEquals(listOf(glm, deepseek), store.list())

        val raw = prefs.values["secure:model_profiles"] as String
        assertTrue(raw.startsWith(KvStore.SECURE_PREFIX))
        assertFalse(raw.contains(keyA))
        assertFalse(raw.contains(keyB))
        assertFalse(raw.contains("glm-4.7"))

        val next = store.upsert(ModelProfile("glm", "glm-5", "https://api.z.ai/api/paas/v4", ""))
        assertEquals("glm-5", next.first { it.nickname == "glm" }.model)
        assertEquals(keyA, next.first { it.nickname == "glm" }.apiKey)
        assertEquals(listOf("ds"), store.remove("GLM").map { it.nickname })
    }

    /* ---------------------------- tool ---------------------------- */

    private val argsProfiles = JsonObject(mapOf("action" to kotlinx.serialization.json.JsonPrimitive("profiles")))
    private fun args(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject(pairs.associate { it.first to kotlinx.serialization.json.JsonPrimitive(it.second) })

    private fun exec(t: ModelSwitchTool, a: JsonObject = argsProfiles): JsonObject =
        Json.parseToJsonElement(runBlocking { t.execute(a) }).jsonObject

    @Test fun toolMetaIsCorrect() {
        val t = tool(settings = FakeSettings(glm))
        assertEquals("model_switch", t.name)
        assertFalse(t.destructive)
        assertTrue(t.description.contains("model"))
        val props = t.parameters.jsonObject["properties"]!!.jsonObject
        assertTrue(props.containsKey("action"))
        assertTrue(props.containsKey("target"))
    }

    @Test fun profilesListsMasksAndNeverLeaksKey() {
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm, deepseek))
        val out = exec(tool(prefs, settings = FakeSettings(ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", keyA))))
        val text = out.toString()
        assertTrue(out["ok"]!!.jsonPrimitive.content == "true")
        assertEquals("glm", out["current"]!!.jsonObject["activeProfile"]!!.jsonPrimitive.content)
        assertEquals("https://api.z.ai/**", out["current"]!!.jsonObject["baseUrlMasked"]!!.jsonPrimitive.content)
        val profiles = out["profiles"]!!.let { Json.parseToJsonElement(it.toString()) }
        assertEquals(2, (profiles as kotlinx.serialization.json.JsonArray).size)
        assertFalse(text.contains(keyA))
        assertFalse(text.contains(keyB))
        assertFalse(text.contains("/api/paas/v4"))
        assertFalse(text.contains("/v1"))
        assertTrue(out["presets"]!!.toString().contains("deepseek-v4.1-flash"))
        assertFalse(text.contains("https://api.deepseek.com/v1"))
    }

    @Test fun currentReadsSettingsOnly() {
        val settings = FakeSettings(ModelProfile("", "glm-4.7", "https://api.z.ai:8443/api/paas/v4", keyA))
        val out = exec(tool(settings = settings), args("action" to "current"))
        assertEquals("true", out["ok"]!!.jsonPrimitive.content)
        assertEquals("glm-4.7", out["model"]!!.jsonPrimitive.content)
        assertEquals("https://api.z.ai:8443/**", out["baseUrlMasked"]!!.jsonPrimitive.content)
        assertEquals("true", out["hasKey"]!!.jsonPrimitive.content)
        assertEquals("", out["activeProfile"]!!.jsonPrimitive.content)
        assertFalse(out.toString().contains(keyA))
    }

    @Test fun switchRequiresTargetAndReportsAvailable() {
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm))
        val out = exec(tool(prefs, settings = FakeSettings(glm)), args("action" to "switch"))
        assertEquals("false", out["ok"]!!.jsonPrimitive.content)
        assertEquals("target_required", out["reason"]!!.jsonPrimitive.content)
        assertTrue(out["available"]!!.toString().contains("\"glm\""))
    }

    @Test fun switchNotFoundAndAmbiguous() {
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm, profile("glm2", "glm-4.7", "https://b.example.com")))
        val settings = FakeSettings(ModelProfile("", "gpt-x", "https://g.example.com", keyB))
        val miss = exec(tool(prefs, settings = settings), args("action" to "switch", "target" to "nope"))
        assertEquals("not_found", miss["reason"]!!.jsonPrimitive.content)
        val amb = exec(tool(prefs, settings = settings), args("action" to "switch", "target" to "glm-4.7"))
        assertEquals("ambiguous", amb["reason"]!!.jsonPrimitive.content)
        assertTrue(amb["candidates"]!!.toString().contains("glm2"))
        // 未命中/歧义都不写设置
        assertTrue(settings.applied.isEmpty())
    }

    @Test fun switchAppliesSettingsSavesPrevAndMasks() {
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm))
        val current = ModelProfile("", "old-model", "https://old.example.com/v1", keyB)
        val settings = FakeSettings(current)
        val out = exec(tool(prefs, settings = settings), args("action" to "switch", "target" to "GLM"))
        val text = out.toString()
        assertEquals("true", out["ok"]!!.jsonPrimitive.content)
        assertEquals("true", out["switched"]!!.jsonPrimitive.content)
        assertEquals("glm", out["nickname"]!!.jsonPrimitive.content)
        assertEquals("glm-4.7", out["model"]!!.jsonPrimitive.content)
        assertEquals("https://api.z.ai/**", out["baseUrlMasked"]!!.jsonPrimitive.content)
        assertEquals("prev-old-model", out["previousSavedAs"]!!.jsonPrimitive.content)
        // 写回三元组
        assertEquals(1, settings.applied.size)
        assertEquals(Triple("glm-4.7", "https://api.z.ai/api/paas/v4", keyA), settings.applied[0])
        // 当前配置已跨档案持久化（key 沿用）
        assertEquals("glm-4.7", settings.current().model)
        assertEquals(keyA, settings.current().apiKey)
        // prev 档案确实落盘
        val saved = ModelProfileStore(KvStore(prefs, FakeCipher)).list()
        assertEquals(listOf("glm", "prev-old-model"), saved.map { it.nickname })
        assertEquals(keyB, saved.first { it.nickname == "prev-old-model" }.apiKey)
        // 输出不含任何 key 或完整 endpoint
        assertFalse(text.contains(keyA))
        assertFalse(text.contains(keyB))
        assertFalse(text.contains("/api/paas/v4"))
        assertFalse(text.contains("old.example.com"))
    }

    @Test fun switchAlreadyActiveDoesNotRewrite() {
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm))
        val settings = FakeSettings(glm)
        val out = exec(tool(prefs, settings = settings), args("action" to "switch", "target" to "glm"))
        assertEquals("true", out["ok"]!!.jsonPrimitive.content)
        assertEquals("false", out["switched"]!!.jsonPrimitive.content)
        assertEquals("true", out["alreadyActive"]!!.jsonPrimitive.content)
        assertTrue(settings.applied.isEmpty())
        assertFalse(out.toString().contains(keyA))
    }

    @Test fun switchWarnsWhenProfileListIsFull() {
        val prefs = FakePrefs()
        val full = (1..ModelProfilesCodec.MAX_PROFILES).map {
            profile("p$it", "m$it", "https://h$it.example.com", keyB)
        }
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(full)
        val settings = FakeSettings(ModelProfile("", "unstored", "https://u.example.com", keyA))
        val out = exec(tool(prefs, settings = settings), args("action" to "switch", "target" to "p1"))
        assertEquals("true", out["ok"]!!.jsonPrimitive.content)
        assertEquals("true", out["switched"]!!.jsonPrimitive.content)
        assertEquals("", out["previousSavedAs"]!!.jsonPrimitive.content)
        assertTrue(out["warnings"]!!.toString().contains("20"))
        assertEquals(ModelProfilesCodec.MAX_PROFILES, ModelProfileStore(KvStore(prefs, FakeCipher)).list().size)
        assertFalse(out.toString().contains(keyA))
    }

    @Test fun storeFailureReturnsStoreErrorWithoutKey() {
        val prefs = FakePrefs()
        // 先正常落盘一条档案，再用「写不进」的 cipher 让切换的自动备份写失败。
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm))
        val settings = FakeSettings(ModelProfile("", "old-model", "https://old.example.com", keyB))
        val out = exec(tool(prefs, WriteFailCipher, settings), args("action" to "switch", "target" to "glm"))
        assertEquals("false", out["ok"]!!.jsonPrimitive.content)
        assertEquals("store_error", out["reason"]!!.jsonPrimitive.content)
        assertFalse(out.toString().contains(keyA))
        assertFalse(out.toString().contains(keyB))
        // 备份写失败 → 不写回设置（不留「设置变了但原配置没备份」的半成品）
        assertTrue(settings.applied.isEmpty())
        assertEquals("old-model", settings.current().model)
    }

    @Test fun storeReadFailureIsNotStoreErrorButEmptyList() {
        // 解密不出来的 secure 条目按「不存在」处理（R55 never crash）：list() 为空，
        // switch 如实报 not_found 而不是谎报存储故障。
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm))
        val settings = FakeSettings(ModelProfile("", "old-model", "https://old.example.com", keyB))
        val out = exec(tool(prefs, BrokenCipher, settings), args("action" to "switch", "target" to "glm"))
        assertEquals("false", out["ok"]!!.jsonPrimitive.content)
        assertEquals("not_found", out["reason"]!!.jsonPrimitive.content)
        assertTrue(settings.applied.isEmpty())
    }

    @Test fun switchWritesKeyWhenCurrentConfigHasNoKey() {
        // 回归：当前配置只填了 model+baseUrl（key 为空）时，UI 的 activeNickname 会显示
        // 「使用中」，但 switch 必须按三元组完全一致判 alreadyActive，否则档案里的 key
        // 永远写不回去（用户以为切了却仍发不出请求）。
        val prefs = FakePrefs()
        ModelProfileStore(KvStore(prefs, FakeCipher)).saveAll(listOf(glm))
        val settings = FakeSettings(ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", ""))
        val out = exec(tool(prefs, settings = settings), args("action" to "switch", "target" to "glm"))
        assertEquals("true", out["ok"]!!.jsonPrimitive.content)
        assertEquals("true", out["switched"]!!.jsonPrimitive.content)
        assertNull(out["alreadyActive"])
        assertEquals(1, settings.applied.size)
        assertEquals(keyA, settings.current().apiKey)
        assertFalse(out.toString().contains(keyA))
        // 当前无 key 不值得备份（isValidApiKey 判否）→ 不产生 prev- 档案
        assertEquals(listOf("glm"), ModelProfileStore(KvStore(prefs, FakeCipher)).list().map { it.nickname })
    }

    @Test fun exactActiveRequiresAllThree() {
        assertTrue(ModelProfilesCodec.isExactActive(glm, glm))
        assertTrue(ModelProfilesCodec.isExactActive(glm, ModelProfile("", " glm-4.7 ", "https://api.z.ai/api/paas/v4/", keyA)))
        assertFalse(ModelProfilesCodec.isExactActive(glm, ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", "")))
        assertFalse(ModelProfilesCodec.isExactActive(glm, ModelProfile("", "glm-4.7", "https://api.z.ai/api/paas/v4", keyB)))
        assertFalse(ModelProfilesCodec.isExactActive(glm, ModelProfile("", "glm-4.7", "https://other.example.com", keyA)))
    }

    @Test fun unknownActionIsReported() {
        val out = exec(tool(settings = FakeSettings(glm)), args("action" to "explode"))
        assertEquals("false", out["ok"]!!.jsonPrimitive.content)
        assertEquals("unknown_action", out["reason"]!!.jsonPrimitive.content)
    }
}
