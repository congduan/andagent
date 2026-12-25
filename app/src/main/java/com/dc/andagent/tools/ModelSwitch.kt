package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI

/**
 * R151：对话内切换大模型（model hot-switch）。
 *
 * 档案（profile） = 昵称 + model + baseUrl + apiKey 四元组；主档仍是
 * [com.dc.andagent.ui.SettingsStore] 的 baseUrl/apiKey/model 三元组（字段不动），
 * 额外档案存 KvStore `secure` 命名空间 key `model_profiles`（Keystore AES-256-GCM
 * 落盘加密，复用 R55）。
 *
 * 安全铁律：
 *  - 任何工具输出 / 错误文案 / 日志都不含 apiKey；
 *  - 端点只出掩码 `scheme://host/<masked>`（丢弃 userinfo/path/query/fragment）；
 *  - 档案 key 互相隔离：切换只覆盖当前 SettingsStore 三元组，不触碰其它档案。
 */

/** 一条模型档案。 */
data class ModelProfile(
    val nickname: String,
    val model: String,
    val baseUrl: String,
    val apiKey: String,
)

/** 切换目标选择结果（纯函数，便于单测）。 */
sealed class ModelProfileSelection {
    data class Found(val profile: ModelProfile) : ModelProfileSelection()
    data class Ambiguous(val nicknames: List<String>) : ModelProfileSelection()
    object NotFound : ModelProfileSelection()
}

/**
 * R151 纯 JVM 逻辑层：档案解析 / 校验 / 掩码 / 选择。
 *
 * 不引用任何 Android API（`java.net.URI` 为纯 Java），JVM 单测可直接覆盖。
 */
object ModelProfilesCodec {
    const val MAX_PROFILES = 20
    const val MAX_NICKNAME = 32
    const val MAX_MODEL = 120
    const val MAX_BASE_URL = 400
    const val MAX_API_KEY = 512

    /**
     * 免费档说明性列举（只给名称与提示，**不含端点与密钥**——端点全部走用户自配）。
     * 见 ROADMAP R151 b)。
     */
    val PRESETS: List<Pair<String, String>> = listOf(
        "deepseek-v4.1-flash" to "通用轻任务免费档示例（端点与密钥请用户在设置页自配，不内置）",
        "glm-4.5-flash" to "中文轻任务免费档示例（端点与密钥请用户在设置页自配，不内置）",
        "hy4free" to "对话/工具调用免费档示例（端点与密钥请用户在设置页自配，不内置）",
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun hasControl(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7f }

    /** 昵称归一：去首尾空白 + 校验；不合法返回 null。 */
    fun normalizeNickname(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > MAX_NICKNAME) return null
        if (hasControl(s) || s.contains('/')) return null
        return s
    }

    /** 模型 id 归一：去首尾空白 + 校验；不合法返回 null。 */
    fun normalizeModel(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > MAX_MODEL) return null
        if (hasControl(s)) return null
        return s
    }

    /** 端点归一：http/https、有 host、**拒绝 userinfo**、去尾部 `/`；不合法返回 null。 */
    fun normalizeBaseUrl(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > MAX_BASE_URL) return null
        if (hasControl(s) || s.contains(' ') || s.contains('\t')) return null
        val uri = runCatching { URI(s) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null) return null
        if (uri.host.isNullOrBlank()) return null
        // 端口须 1..65535（`:0`、`host:99999` 之类一律拒绝；与 TS `new URL` 接受域对齐）。
        val port = uri.port
        if (port != -1 && (port < 1 || port > 65535)) return null
        return s.trimEnd('/')
    }

    /** api key 校验：非空白、无控制字符/空格、长度上限；不合法返回 false。 */
    fun isValidApiKey(raw: String?): Boolean {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > MAX_API_KEY) return false
        if (hasControl(s) || s.contains(' ')) return false
        return true
    }

    /** 端点掩码：`scheme://host[:port]/<masked>`；解析失败返回 `"**"`。永不包含 userinfo/path/query。 */
    fun maskBaseUrl(url: String?): String {
        val s = url?.trim().orEmpty()
        if (s.isEmpty()) return ""
        val uri = runCatching { URI(s) }.getOrNull() ?: return "**"
        val scheme = uri.scheme?.lowercase() ?: return "**"
        if (scheme != "http" && scheme != "https") return "**"
        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) return "**"
        // 默认端口（http 80 / https 443）不显示——与 TS `new URL`（会剥掉默认端口）同口径。
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port > 0 && uri.port != defaultPort) ":${uri.port}" else ""
        return "$scheme://$host$port/**"
    }

    /** 从 KV 原始值解析档案：容错（垃圾/缺字段/超长/控制字符丢弃该条，昵称去重保留首个，上限 20）。 */
    fun parseProfiles(raw: String?): List<ModelProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return emptyList()
        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["profiles"] as? JsonArray) ?: return emptyList()
            else -> return emptyList()
        }
        val out = ArrayList<ModelProfile>()
        val seen = HashSet<String>()
        for (el in array) {
            val obj = el as? JsonObject ?: continue
            val nickname = normalizeNickname((obj["nickname"] as? JsonPrimitive)?.strictStringOrNull()) ?: continue
            val model = normalizeModel((obj["model"] as? JsonPrimitive)?.strictStringOrNull()) ?: continue
            val baseUrl = normalizeBaseUrl((obj["baseUrl"] as? JsonPrimitive)?.strictStringOrNull()) ?: continue
            val rawKey = (obj["apiKey"] as? JsonPrimitive)?.strictStringOrNull()
            val apiKey = rawKey?.trim().orEmpty()
            if (!isValidApiKey(apiKey)) continue
            val dedupe = nickname.lowercase()
            if (!seen.add(dedupe)) continue
            out.add(ModelProfile(nickname, model, baseUrl, apiKey))
            if (out.size >= MAX_PROFILES) break
        }
        return out
    }

    /**
     * 只接受 JSON 字符串原语（与 TS `typeof o.x === "string"` 对齐）：数字/布尔/null
     * 不再被 `contentOrNull` 宽松转成 `"123"`/`"true"`，避免写入一条 TS 侧会判损坏的档案。
     */
    private fun JsonPrimitive.strictStringOrNull(): String? = if (this.isString) this.content else null

    /**
     * 昵称大小写不敏感同键覆盖；不存在则追加。语义（R151 简报）：
     *  - 已存在同键档案时，传入 apiKey 为空串/空白 → 沿用旧档案的 apiKey（设置页编辑
     *    昵称/模型/端点时无需重填 key）；
     *  - 新昵称必须带合法 apiKey，否则视为无效写入（原样返回，不新增条目）；
     *  - 传入条目本身不合法（昵称/模型/端点/长度上限）→ 原样返回。
     */
    fun upsert(profiles: List<ModelProfile>, profile: ModelProfile): List<ModelProfile> {
        val nickname = normalizeNickname(profile.nickname) ?: return profiles
        val model = normalizeModel(profile.model) ?: return profiles
        val baseUrl = normalizeBaseUrl(profile.baseUrl) ?: return profiles
        val key = nickname.lowercase()
        val existing = profiles.firstOrNull { it.nickname.lowercase() == key }
        val rawKey = profile.apiKey.trim()
        val apiKey = when {
            rawKey.isNotEmpty() -> if (isValidApiKey(rawKey)) rawKey else return profiles
            existing != null -> existing.apiKey
            else -> return profiles
        }
        val clean = ModelProfile(nickname, model, baseUrl, apiKey)
        return if (existing != null) {
            profiles.map { if (it.nickname.lowercase() == key) clean else it }
        } else {
            profiles + clean
        }
    }

    fun remove(profiles: List<ModelProfile>, nickname: String): List<ModelProfile> {
        val key = nickname.trim().lowercase()
        return profiles.filter { it.nickname.lowercase() != key }
    }

    /** 选择切换目标：先昵称精确（大小写不敏感），再模型 id 精确（大小写不敏感）。 */
    fun select(profiles: List<ModelProfile>, target: String?): ModelProfileSelection {
        val t = target?.trim().orEmpty()
        if (t.isEmpty()) return ModelProfileSelection.NotFound
        val byNick = profiles.filter { it.nickname.equals(t, ignoreCase = true) }
        if (byNick.size == 1) return ModelProfileSelection.Found(byNick[0])
        if (byNick.size > 1) return ModelProfileSelection.Ambiguous(byNick.map { it.nickname })
        val byModel = profiles.filter { it.model.equals(t, ignoreCase = true) }
        return when (byModel.size) {
            0 -> ModelProfileSelection.NotFound
            1 -> ModelProfileSelection.Found(byModel[0])
            else -> ModelProfileSelection.Ambiguous(byModel.map { it.nickname })
        }
    }

    /**
     * 三元组完全一致（alreadyActive 判定专用）：model + 归一 baseUrl + apiKey 三项都相同。
     *
     * 与 [activeNickname] 的展示口径刻意不同：后者在「当前未存 key」时按 model+baseUrl
     * 也算命中（UI 上标「使用中」），但 switch 若照此判 alreadyActive 就会跳过写回，
     * 导致「当前只配了 model/baseUrl、没有 key」的用户切到同名档案后永远拿不到 key。
     */
    fun isExactActive(profile: ModelProfile, current: ModelProfile): Boolean =
        profile.model == current.model.trim() &&
            profile.baseUrl == normalizeBaseUrl(current.baseUrl) &&
            profile.apiKey == current.apiKey.trim()

    /** 当前配置命中的档案昵称（model+baseUrl 相同，且 key 相同或当前未存 key）；无命中返回 null。 */
    fun activeNickname(profiles: List<ModelProfile>, current: ModelProfile): String? {
        val model = current.model.trim()
        val baseUrl = normalizeBaseUrl(current.baseUrl)
        if (model.isEmpty() || baseUrl == null) return null
        val hit = profiles.firstOrNull {
            it.model == model && it.baseUrl == baseUrl &&
                (current.apiKey.isBlank() || it.apiKey == current.apiKey)
        }
        return hit?.nickname
    }

    fun toJsonElement(profiles: List<ModelProfile>): JsonArray = buildJsonArray {
        for (p in profiles) {
            add(buildJsonObject {
                put("nickname", p.nickname)
                put("model", p.model)
                put("baseUrl", p.baseUrl)
                put("apiKey", p.apiKey)
            })
        }
    }

    fun toJson(profiles: List<ModelProfile>): String = toJsonElement(profiles).toString()

    /** 切换前当前配置是否值得自动备份为 `prev-<model>` 档案。 */
    fun shouldBackupCurrent(profiles: List<ModelProfile>, current: ModelProfile): Boolean {
        val model = normalizeModel(current.model) ?: return false
        val baseUrl = normalizeBaseUrl(current.baseUrl) ?: return false
        if (!isValidApiKey(current.apiKey)) return false
        return profiles.none { it.model == model && it.baseUrl == baseUrl && it.apiKey == current.apiKey }
    }

    /** 自动备份昵称：`prev-<model>`（清洗 `/` 与控制字符，截断 32 字符），撞名加 `-2`/`-3`… */
    fun previousNickname(profiles: List<ModelProfile>, currentModel: String): String? {
        val clean = currentModel.map { if (it == '/' || it.code < 0x20 || it.code == 0x7f) '-' else it }.joinToString("").trim()
        if (clean.isEmpty()) return null
        val base = ("prev-" + clean).take(MAX_NICKNAME)
        val taken = profiles.map { it.nickname.lowercase() }.toHashSet()
        if (taken.add(base.lowercase())) return base
        for (i in 2..99) {
            val suffix = "-$i"
            val candidate = (base.take(MAX_NICKNAME - suffix.length) + suffix)
            if (taken.add(candidate.lowercase())) return candidate
        }
        return null
    }
}

/** 设置端口（生产接 SettingsStore，测试注入假实现）。 */
interface ModelSettingsPort {
    fun current(): ModelProfile
    fun apply(model: String, baseUrl: String, apiKey: String)
}

/** 档案持久化：KvStore `secure/model_profiles`（落盘加密）。 */
class ModelProfileStore(private val kv: KvStore) {

    fun list(): List<ModelProfile> {
        val el: JsonElement? = kv.get(KvStore.SECURE_NAMESPACE, KEY)
        return ModelProfilesCodec.parseProfiles(el?.toString())
    }

    fun saveAll(profiles: List<ModelProfile>) {
        require(profiles.size <= ModelProfilesCodec.MAX_PROFILES) { "档案上限 ${ModelProfilesCodec.MAX_PROFILES}" }
        kv.set(KvStore.SECURE_NAMESPACE, KEY, ModelProfilesCodec.toJsonElement(profiles))
    }

    fun upsert(profile: ModelProfile): List<ModelProfile> = synchronized(LOCK) {
        val next = ModelProfilesCodec.upsert(list(), profile)
        require(next.size <= ModelProfilesCodec.MAX_PROFILES) { "档案上限 ${ModelProfilesCodec.MAX_PROFILES}" }
        saveAll(next)
        next
    }

    fun remove(nickname: String): List<ModelProfile> = synchronized(LOCK) {
        val next = ModelProfilesCodec.remove(list(), nickname)
        saveAll(next)
        next
    }

    /**
     * 一次串行事务的结果：[next] 非空表示要落盘的档案；[afterSave] 在 saveAll 成功
     * 之后、仍在同一把 [LOCK] 内执行（用于把「写回设置」纳入同一临界区）。
     */
    class LockOutcome<T>(
        val next: List<ModelProfile>?,
        val value: T,
        val afterSave: (() -> Unit)? = null,
    )

    /**
     * 切换流程的读-改-写串行闸（跨实例：工具与设置页共用同一把锁）。
     * `saveAll` 失败直接抛出（[afterSave] 不会执行）；`afterSave` 与落盘同临界区，
     * 其它切换无法在「读当前配置 → 备份 → 写回设置」之间插入。
     */
    fun <T> withLock(block: (List<ModelProfile>) -> LockOutcome<T>): T = synchronized(LOCK) {
        val current = list()
        val outcome = block(current)
        if (outcome.next != null) saveAll(outcome.next)
        outcome.afterSave?.invoke()
        outcome.value
    }

    companion object {
        const val KEY = "model_profiles"
        private val LOCK = Any()
    }
}

/**
 * R151 `model_switch`：profiles（只读列档案）/ switch（切换）/ current（当前模型）。
 * 非破坏性；所有输出不含 apiKey，端点只出掩码。
 */
class ModelSwitchTool(
    private val store: ModelProfileStore,
    private val settings: ModelSettingsPort,
    override val name: String,
) : Tool {

    override val description: String =
        "对话内切换大模型（model hot-switch）。action=profiles（默认）列出已保存的模型档案（昵称/模型/掩码端点，绝不含 api key）、当前模型与免费档示例提示；" +
            "action=switch 按 target（档案昵称或模型 id）切换——把该档案的 model/baseUrl/apiKey 写回当前设置，下一轮模型请求即用新端点；" +
            "切换前若当前配置尚未存为档案，会自动备份为 prev-<model> 档案避免丢失（结果 previousSavedAs 字段如实回报）。" +
            "action=current 只读当前模型与掩码端点。档案在 设置→模型→模型档案 里增删；api key 永不出现在对话中。" +
            "不自动切换：重推理/轻任务差异时先向用户建议切换并说明理由，由用户决定。"

    override val parameters: JsonElement = schemaOf(
        "action" to strParam("profiles（默认，列出档案，只读）| switch（切换到指定档案）| current（当前模型，只读）"),
        "target" to strParam("action=switch 时必填：档案昵称或模型 id（大小写不敏感）"),
    )

    override suspend fun execute(args: JsonObject): String {
        val action = (args.strArg("action") ?: "profiles").trim().lowercase()
        return try {
            when (action) {
                "profiles", "list", "list_profiles" -> profilesJson()
                "current", "status" -> currentJson()
                "switch" -> switchJson(args.strArg("target"))
                else -> errorJson(action, "unknown_action", "未知 action：$action（可用 profiles / switch / current）", emptyList())
            }
        } catch (e: Throwable) {
            // S2: 固定文案 + 异常类名，绝不拼接 e.message（长期守住「错误不带 key」）。
            errorJson(action, "store_error", "档案存储读写失败（${e.javaClass.simpleName}）", emptyList())
        }
    }

    private fun profilesJson(): String {
        val profiles = store.list()
        val current = settings.current()
        val active = ModelProfilesCodec.activeNickname(profiles, current)
        return buildJsonObject {
            put("ok", true)
            put("action", "profiles")
            putJsonObject("current") {
                put("model", current.model)
                put("baseUrlMasked", ModelProfilesCodec.maskBaseUrl(current.baseUrl))
                put("hasKey", current.apiKey.isNotBlank())
                if (active != null) put("activeProfile", active) else put("activeProfile", "")
            }
            putJsonArray("profiles") {
                for (p in profiles) {
                    add(buildJsonObject {
                        put("nickname", p.nickname)
                        put("model", p.model)
                        put("baseUrlMasked", ModelProfilesCodec.maskBaseUrl(p.baseUrl))
                        put("hasKey", p.apiKey.isNotBlank())
                        put("active", p.nickname == active)
                    })
                }
            }
            putJsonArray("presets") {
                for ((nick, note) in ModelProfilesCodec.PRESETS) {
                    add(buildJsonObject {
                        put("nickname", nick)
                        put("note", note)
                    })
                }
            }
            put("note", "档案在 设置→模型→模型档案 管理；api key 永不出现在对话中；presets 仅为免费档示例提示，端点与密钥全部由用户自配。")
        }.toString()
    }

    private fun currentJson(): String {
        val current = settings.current()
        val active = runCatching { ModelProfilesCodec.activeNickname(store.list(), current) }.getOrNull()
        return buildJsonObject {
            put("ok", true)
            put("action", "current")
            put("model", current.model)
            put("baseUrlMasked", ModelProfilesCodec.maskBaseUrl(current.baseUrl))
            put("hasKey", current.apiKey.isNotBlank())
            if (active != null) put("activeProfile", active) else put("activeProfile", "")
        }.toString()
    }

    private fun switchJson(target: String?): String {
        val t = target?.trim().orEmpty()
        if (t.isEmpty()) {
            val available = runCatching { store.list().map { it.nickname } }.getOrDefault(emptyList())
            return errorJson("switch", "target_required", "action=switch 需要 target（档案昵称或模型 id）", available)
        }
        var outcome: String? = null
        var failure: String? = null
        // F6: 读当前配置 → 备份 → 写回设置 全部在同一把 LOCK 内完成（LockOutcome.afterSave），
        // 并发切换无法在备份与写回之间插入；备份落盘失败时不写设置（不留半成品）。
        store.withLock { profiles ->
            val sel = ModelProfilesCodec.select(profiles, t)
            when (sel) {
                is ModelProfileSelection.NotFound -> {
                    failure = errorJson("switch", "not_found", "没有匹配 \"$t\" 的档案或模型 id", profiles.map { it.nickname })
                    ModelProfileStore.LockOutcome(null, Unit)
                }
                is ModelProfileSelection.Ambiguous -> {
                    failure = buildJsonObject {
                        put("ok", false)
                        put("action", "switch")
                        put("reason", "ambiguous")
                        put("message", "目标 \"$t\" 命中多个档案，请用档案昵称指定")
                        putJsonArray("candidates") { sel.nicknames.forEach { add(JsonPrimitive(it)) } }
                        putJsonArray("available") { profiles.forEach { add(JsonPrimitive(it.nickname)) } }
                    }.toString()
                    ModelProfileStore.LockOutcome(null, Unit)
                }
                is ModelProfileSelection.Found -> {
                    val profile = sel.profile
                    val current = settings.current()
                    val active = ModelProfilesCodec.isExactActive(profile, current)
                    if (active) {
                        outcome = buildJsonObject {
                            put("ok", true)
                            put("action", "switch")
                            put("switched", false)
                            put("alreadyActive", true)
                            put("nickname", profile.nickname)
                            put("model", profile.model)
                            put("baseUrlMasked", ModelProfilesCodec.maskBaseUrl(profile.baseUrl))
                            put("note", "已经是当前使用的档案，无需切换。")
                        }.toString()
                        ModelProfileStore.LockOutcome(null, Unit)
                    } else {
                        var warnings = emptyList<String>()
                        var savedAs: String? = null
                        var next: List<ModelProfile>? = null
                        if (ModelProfilesCodec.shouldBackupCurrent(profiles, current)) {
                            val nick = ModelProfilesCodec.previousNickname(profiles, current.model)
                            if (nick != null && profiles.size < ModelProfilesCodec.MAX_PROFILES) {
                                val prev = ModelProfile(nick, current.model.trim(), current.baseUrl.trim().trimEnd('/'), current.apiKey.trim())
                                next = profiles + prev
                                savedAs = nick
                            } else {
                                warnings = warnings + "当前配置未自动备份（档案已满 ${ModelProfilesCodec.MAX_PROFILES} 条或模型名不可用）；如需保留请先在设置页保存档案。"
                            }
                        }
                        val savedAsFinal = savedAs
                        val warningsFinal = warnings
                        outcome = buildJsonObject {
                            put("ok", true)
                            put("action", "switch")
                            put("switched", true)
                            put("nickname", profile.nickname)
                            put("model", profile.model)
                            put("baseUrlMasked", ModelProfilesCodec.maskBaseUrl(profile.baseUrl))
                            if (savedAsFinal != null) put("previousSavedAs", savedAsFinal) else put("previousSavedAs", "")
                            if (warningsFinal.isNotEmpty()) putJsonArray("warnings") { warningsFinal.forEach { add(JsonPrimitive(it)) } }
                            put("note", "已写回当前设置；下一次模型请求即用新端点（key 不在此回执中）。")
                        }.toString()
                        ModelProfileStore.LockOutcome(next, Unit) {
                            settings.apply(profile.model, profile.baseUrl, profile.apiKey)
                        }
                    }
                }
            }
        }
        return outcome ?: failure ?: errorJson("switch", "internal_error", "切换未完成", emptyList())
    }

    private fun errorJson(action: String, reason: String, message: String, available: List<String>): String =
        buildJsonObject {
            put("ok", false)
            put("action", action)
            put("reason", reason)
            put("message", message)
            if (available.isNotEmpty()) putJsonArray("available") { available.forEach { add(JsonPrimitive(it)) } }
        }.toString()

    companion object {
        const val TOOL_NAME = "model_switch"
    }
}
