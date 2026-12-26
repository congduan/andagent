package com.dc.andagent.tools

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * R119②: 联动模板配置规则（纯 JVM，与 web/src/automationSetup.ts 一一对应）。
 * 只处理占位符提取、参数校验、配置编码、参数替换；不做 Android IO。
 */
object AutomationSetupRules {
    const val NAMESPACE = "automation_templates"
    const val MAX_VALUE_LENGTH = 400
    val RUNTIME_TOKENS = setOf("CRON_TASK_ID")

    private val PLACEHOLDER = Regex("<([A-Z][A-Z0-9_]*)>")
    private val KEY_PATTERN = Regex("^[A-Z][A-Z0-9_]*$")
    private val DANGEROUS_PARAM_KEYS = setOf("__proto__", "constructor", "prototype")

    private fun isWhitespaceCode(code: Int): Boolean =
        code == 0x0009 || code == 0x000A || code == 0x000B || code == 0x000C ||
            code == 0x000D || code == 0x0020 || code == 0x0085 || code == 0x00A0 ||
            code == 0x1680 || code in 0x2000..0x200A || code == 0x2028 || code == 0x2029 ||
            code == 0x202F || code == 0x205F || code == 0x3000

    /**
     * R119② 必修⑥: 显式 Unicode White_Space 集合的 trim（不含 U+FEFF）。
     * 与 web trimWs 字符集逐项一致。
     */
    fun trimWs(s: String): String {
        var start = 0
        var end = s.length
        while (start < end && isWhitespaceCode(s[start].code)) start++
        while (end > start && isWhitespaceCode(s[end - 1].code)) end--
        return if (start == 0 && end == s.length) s else s.substring(start, end)
    }

    const val NOTE_ZH =
        "配置只保存开关与占位符参数（KV 命名空间 automation_templates），不会自动执行模板，也不会自动创建 cron/脚本；" +
            "仍需按 automation_templates detail 给出的 steps 逐项调用工具并确认。未填参数与运行时占位符（如 <CRON_TASK_ID>）会原样保留在 steps 中。" +
            "参数里不要放密码、密钥、令牌等敏感值，只放昵称、SSID、路径。"
    const val NOTE_EN =
        "Config only saves toggles and placeholder parameters (KV namespace automation_templates) and never executes templates automatically " +
            "or creates cron jobs/scripts; you still need to call tools one by one following the steps from automation_templates detail and ask the user to confirm. " +
            "Unfilled parameters and runtime placeholders (such as <CRON_TASK_ID>) are kept as-is in steps. " +
            "Do not put passwords, keys, tokens or other secrets in parameters — only nicknames, SSIDs and paths."

    fun note(lang: String): String = if (lang == "en") NOTE_EN else NOTE_ZH

    /** 从文本中按出现顺序提取 <PLACEHOLDER> 并去重。 */
    fun placeholdersIn(text: String): List<String> {
        val seen = LinkedHashSet<String>()
        for (m in PLACEHOLDER.findAll(text)) seen.add(m.groupValues[1])
        return seen.toList()
    }

    /** 模板全部占位符（所有 step.args 按出现顺序去重）。 */
    fun templatePlaceholders(tpl: AutomationTemplate): List<String> {
        val seen = LinkedHashSet<String>()
        for (step in tpl.steps) seen.addAll(placeholdersIn(step.args))
        return seen.toList()
    }

    /** 可编辑占位符 = 全部占位符去掉运行时占位符（保持顺序）。 */
    fun editablePlaceholders(tpl: AutomationTemplate): List<String> =
        templatePlaceholders(tpl).filter { it !in RUNTIME_TOKENS }

    fun runtimePlaceholders(tpl: AutomationTemplate): List<String> =
        templatePlaceholders(tpl).filter { it in RUNTIME_TOKENS }

    /** 键归一化：trim → 两端 < > 剥掉 → 大写。 */
    fun normalizeParamKey(raw: String): String {
        var s = trimWs(raw)
        if (s.length >= 2 && s.startsWith("<") && s.endsWith(">")) {
            s = s.substring(1, s.length - 1)
        }
        return s.uppercase(Locale.ROOT)
    }

    /** 值校验（调用方/内部先 trim）；合法返回 null，否则返回错误码。 */
    fun validateParamValue(raw: String): String? {
        val value = trimWs(raw)
        if (value.isEmpty()) return null
        if (value.length > MAX_VALUE_LENGTH) return "too_long"
        for (ch in value) {
            val code = ch.code
            if (code < 0x20 || code == 0x7F) return "bad_chars"
            if (ch == '<' || ch == '>' || ch == '\'' || ch == '"' || ch == '\\' || ch == '`' || ch == '$') {
                return "bad_chars"
            }
        }
        return null
    }

    data class ParamError(val key: String, val code: String)

    data class ParamValidation(
        val ok: Boolean,
        val normalized: Map<String, String>,
        val errors: List<ParamError>
    )

    /**
     * 整批校验。normalized 包含全部合法键的 trim 后值（空字符串表示删除该键）。
     * 任何键非法则 ok=false，errors 列出全部问题，调用方不得做部分写入。
     */
    fun validateParams(tpl: AutomationTemplate, params: Map<String, String>): ParamValidation {
        val editable = editablePlaceholders(tpl)
        val normalized = LinkedHashMap<String, String>()
        val errors = mutableListOf<ParamError>()
        for ((rawKey, rawValue) in params) {
            val key = normalizeParamKey(rawKey)
            if (!KEY_PATTERN.matches(key)) {
                errors.add(ParamError(key, "bad_key_format"))
                continue
            }
            if (key in RUNTIME_TOKENS) {
                errors.add(ParamError(key, "runtime_key"))
                continue
            }
            if (key !in editable) {
                errors.add(ParamError(key, "unknown_key"))
                continue
            }
            val value = trimWs(rawValue)
            val code = validateParamValue(value)
            if (code != null) {
                errors.add(ParamError(key, code))
                continue
            }
            normalized[key] = value
        }
        return ParamValidation(errors.isEmpty(), normalized, errors)
    }

    data class AutomationConfig(
        val enabled: Boolean = false,
        val params: Map<String, String> = emptyMap(),
        val updatedAt: Long = 0L
    )

    fun defaultConfig(): AutomationConfig = AutomationConfig()

    /** 宽容解析：损坏/非法 JSON 一律回落默认配置（enabled=false, params={}, updatedAt=0）。 */
    fun parseAutomationConfig(raw: String?): AutomationConfig {
        if (raw == null || trimWs(raw).isEmpty()) return defaultConfig()
        val root = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return defaultConfig()
        val enabled = (root["enabled"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.booleanOrNull ?: false
        val params = LinkedHashMap<String, String>()
        val paramsObj = root["params"] as? JsonObject
        if (paramsObj != null) {
            for ((k, v) in paramsObj) {
                if (k in DANGEROUS_PARAM_KEYS) continue
                if (v is JsonPrimitive && v.isString) {
                    val value = v.content
                    if (value.isNotEmpty()) params[k] = value
                }
            }
        }
        val updatedAt = (root["updatedAt"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.longOrNull
            ?.takeIf { it >= 0L } ?: 0L
        return AutomationConfig(enabled = enabled, params = params, updatedAt = updatedAt)
    }

    fun encodeAutomationConfig(cfg: AutomationConfig): String = buildJsonObject {
        put("enabled", cfg.enabled)
        put("params", JsonObject(cfg.params.mapValues { JsonPrimitive(it.value) }))
        put("updatedAt", cfg.updatedAt)
    }.toString()

    data class AppliedStep(val tool: String, val args: String, val pending: List<String>)

    data class ApplyResult(
        val steps: List<AppliedStep>,
        val missing: List<String>,
        val runtime: List<String>,
        val error: String?
    )

    data class SanitizedParams(
        val filled: Map<String, String>,
        val invalid: List<ParamError>
    )

    /**
     * R119② 必修④: 只保留可编辑占位符键且值经 validateParamValue 校验后仍合法的参数。
     * 非法旧值（例如经通用 kv_set 绕过写入）不进入 filled，列入 invalid。
     */
    fun sanitizeFilledParams(tpl: AutomationTemplate, params: Map<String, String>): SanitizedParams {
        val filled = LinkedHashMap<String, String>()
        val invalid = mutableListOf<ParamError>()
        for (key in editablePlaceholders(tpl)) {
            val raw = params[key] ?: continue
            val value = trimWs(raw)
            if (value.isEmpty()) continue
            val code = validateParamValue(value)
            if (code != null) {
                invalid.add(ParamError(key, code))
                continue
            }
            filled[key] = value
        }
        return SanitizedParams(filled, invalid)
    }

    fun invalidStoredParamsMessage(invalid: List<ParamError>, lang: String): String =
        invalid.joinToString("; ") { e ->
            if (lang == "en") {
                "stored value for <${e.key}> is invalid (${e.code}); please re-save it"
            } else {
                "参数 <${e.key}> 的已保存值非法（${e.code}），请重新保存该参数"
            }
        }

    private val JSON_NUMBER = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")
    private val JSON_STRUCT = "{}[]:,"

    /**
     * 严格 JSON 对象解析：kotlinx.serialization 的 Json.parseToJsonElement 会接受未加引号的
     * 字面量（如 `{"x":abc}`），而 web 侧 JSON.parse 会拒绝。两端规则必须一致，故先做词法校验：
     * 只放行带引号字符串、JSON 数字、true/false/null 与结构字符/空白。
     */
    fun parseStrictJsonObject(text: String): JsonObject? {
        if (!hasStrictJsonTokens(text)) return null
        val el = runCatching { Json.parseToJsonElement(text) }.getOrNull()
        return el as? JsonObject
    }

    private fun hasStrictJsonTokens(text: String): Boolean {
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c == '"' -> {
                    i++
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '\\') { i += 2; continue }
                        if (ch == '"') break
                        if (ch.code < 0x20) return false
                        i++
                    }
                    if (i >= n) return false
                    i++
                }
                c == ' ' || c == '\t' || c == '\n' || c == '\r' || c in JSON_STRUCT -> i++
                else -> {
                    val start = i
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '"' || ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch in JSON_STRUCT) break
                        i++
                    }
                    val token = text.substring(start, i)
                    if (!JSON_NUMBER.matches(token) && token != "true" && token != "false" && token != "null") return false
                }
            }
        }
        return true
    }

    /**
     * 仅替换 step.args 字符串里的已填可编辑占位符；未填参数与运行时占位符保持原样并列入 pending。
     * 每步替换后必须是合法 JSON 对象，否则整体返回 error（不返回部分 steps 给调用方使用）。
     */
    fun applyAutomationParams(
        tpl: AutomationTemplate,
        params: Map<String, String>,
        lang: String = AutomationCatalog.uiLang()
    ): ApplyResult {
        val editable = editablePlaceholders(tpl)
        val sanitized = sanitizeFilledParams(tpl, params)
        val filled = sanitized.filled
        val runtime = runtimePlaceholders(tpl)
        val missing = editable.filter { filled[it].isNullOrEmpty() }
        if (sanitized.invalid.isNotEmpty()) {
            return ApplyResult(
                emptyList(),
                missing,
                runtime,
                invalidStoredParamsMessage(sanitized.invalid, lang)
            )
        }
        val applied = mutableListOf<AppliedStep>()
        for ((idx, step) in tpl.steps.withIndex()) {
            val phs = placeholdersIn(step.args)
            var out = step.args
            for (p in phs) {
                if (p in RUNTIME_TOKENS) continue
                val value = filled[p]
                if (!value.isNullOrEmpty()) out = out.replace("<$p>", value)
            }
            val pending = phs.filter { it in RUNTIME_TOKENS || filled[it].isNullOrEmpty() }
            val parsed = parseStrictJsonObject(out)
            if (parsed == null) {
                val message = if (lang == "en") {
                    "step ${idx + 1} (${step.tool}) is not a valid JSON object after placeholder substitution"
                } else {
                    "第 ${idx + 1} 步（${step.tool}）替换占位符后不是合法 JSON 对象"
                }
                return ApplyResult(applied, missing, runtime, message)
            }
            applied.add(AppliedStep(step.tool, out, pending))
        }
        return ApplyResult(applied, missing, runtime, null)
    }
}

/**
 * R119②: 联动模板配置工具（非 destructive）。
 * 只把开关与占位符参数保存到 KV（namespace=automation_templates，key=模板 id），不会自动执行模板。
 */
class AutomationSetupTool(
    private val context: Context,
    private val now: () -> Long = { System.currentTimeMillis() }
) : Tool {
    override val name = "automation_template_config"

    override val description =
        "保存联动模板的开关与占位符参数到 KV（命名空间 automation_templates，key=模板 id），不会自动执行模板，也不会自动创建 cron/脚本；" +
            "执行仍需按 automation_templates detail 的 steps 逐项调用真实工具并让用户确认。" +
            "action=list（默认）列出各模板配置；get 查看单个模板；set 用 params_json（JSON 对象字符串 {\"KEY\":\"value\"}，空值删除该键）保存参数，" +
            "可用 enabled 同时设置开关；enable/disable 切换开关；preview 只读预览替换后的 steps。" +
            "不要把密码、密钥、令牌写进参数（只放昵称、SSID、路径等）；CRON_TASK_ID 等运行时占位符不可配置。" +
            "Saves toggles and placeholder params to KV only; never executes templates or creates cron/scripts; " +
            "follow automation_templates detail steps with real tools and user confirmation; never put secrets in params; " +
            "runtime placeholders like CRON_TASK_ID are not configurable."

    override val parameters = schemaOf(
        "action" to strParam("list（默认）| get | set | enable | disable | preview"),
        "id" to strParam("除 list 外必填：模板 id，不区分大小写，trim 后匹配"),
        "params_json" to strParam("action=set 时可选：JSON 对象字符串 {\"KEY\":\"value\"}，值为 trim 后空字符串表示删除该键"),
        "enabled" to boolParam("action=set 时可选：同时设置开关"),
        "lang" to strParam("zh 或 en，缺省用当前界面语言")
    )

    private val store = KvStore(context)

    override suspend fun execute(args: JsonObject): String {
        // R119② 必修（二轮）: 直接取原始字符串，判空/归一化统一用显式 trimWs，与 web 侧一致。
        val rawAction = args.rawStrArg("action")
        val action = AutomationSetupRules.trimWs(rawAction ?: "").lowercase(Locale.ROOT).ifEmpty { "list" }
        val lang = AutomationCatalog.resolveLang(args.rawStrArg("lang"))
        return try {
            when (action) {
                "list" -> listJson(lang)
                "get", "set", "enable", "disable", "preview" -> handleWithId(action, args, lang)
                else -> localizedError(
                    lang,
                    "action 只能为 list/get/set/enable/disable/preview（收到：${rawAction ?: ""}）",
                    "action must be list/get/set/enable/disable/preview (got: ${rawAction ?: ""})"
                )
            }
        } catch (e: Throwable) {
            "ERROR: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun localizedError(lang: String, zh: String, en: String): String =
        "ERROR: " + if (lang == "en") en else zh

    private fun handleWithId(action: String, args: JsonObject, lang: String): String {
        val available = AutomationCatalog.ids(context).joinToString(", ")
        val rawId = args.rawStrArg("id")
        if (rawId == null || AutomationSetupRules.trimWs(rawId).isEmpty()) {
            return localizedError(
                lang,
                "action=$action 需要 id（可用：$available）",
                "action=$action requires id (available: $available)"
            )
        }
        val tpl = AutomationCatalog.findRaw(context, rawId, lang)
            ?: return localizedError(
                lang,
                "未知模板 id=$rawId；可用：$available",
                "unknown template id=$rawId; available: $available"
            )
        return when (action) {
            "get" -> detailJson(tpl, readConfig(tpl.id), lang).toString()
            "set" -> handleSet(tpl, args, lang)
            "enable" -> updateEnabled(tpl, true, "enabled", lang)
            "disable" -> updateEnabled(tpl, false, "disabled", lang)
            "preview" -> previewJson(tpl, lang)
            else -> localizedError(
                lang,
                "action 只能为 list/get/set/enable/disable/preview（收到：$action）",
                "action must be list/get/set/enable/disable/preview (got: $action)"
            )
        }
    }

    private fun stringArray(values: List<String>): JsonArray =
        JsonArray(values.map { JsonPrimitive(it) })

    private fun invalidParamsJson(invalid: List<AutomationSetupRules.ParamError>): JsonArray =
        JsonArray(invalid.map {
            buildJsonObject {
                put("key", it.key)
                put("code", it.code)
            }
        })

    private fun listJson(lang: String): String {
        val items = AutomationCatalog.ids(context).mapNotNull { id ->
            val tpl = AutomationCatalog.findRaw(context, id, lang) ?: return@mapNotNull null
            val cfg = readConfig(tpl.id)
            val editable = AutomationSetupRules.editablePlaceholders(tpl)
            val sanitized = AutomationSetupRules.sanitizeFilledParams(tpl, cfg.params)
            val filled = sanitized.filled
            val missing = editable.filter { filled[it].isNullOrEmpty() }
            buildJsonObject {
                put("id", tpl.id)
                put("title", AutomationCatalog.localized(tpl.title, lang))
                put("enabled", cfg.enabled)
                put("filled", filled.size)
                put("editable", editable.size)
                put("missing", stringArray(missing))
                put("params", JsonObject(filled.mapValues { JsonPrimitive(it.value) }))
                put("updatedAt", cfg.updatedAt)
                put("invalidParams", invalidParamsJson(sanitized.invalid))
            }
        }
        return buildJsonObject {
            put("count", items.size)
            put("templates", JsonArray(items))
            put("note", AutomationSetupRules.note(lang))
        }.toString()
    }

    private fun detailJson(tpl: AutomationTemplate, cfg: AutomationSetupRules.AutomationConfig, lang: String): JsonObject {
        val all = AutomationSetupRules.templatePlaceholders(tpl)
        val editable = AutomationSetupRules.editablePlaceholders(tpl)
        val sanitized = AutomationSetupRules.sanitizeFilledParams(tpl, cfg.params)
        val filled = sanitized.filled
        val missing = editable.filter { filled[it].isNullOrEmpty() }
        val pending = all.filter {
            it in AutomationSetupRules.RUNTIME_TOKENS || filled[it].isNullOrEmpty()
        }
        return buildJsonObject {
            put("id", tpl.id)
            put("title", AutomationCatalog.localized(tpl.title, lang))
            put("enabled", cfg.enabled)
            put("params", JsonObject(filled.mapValues { JsonPrimitive(it.value) }))
            put("updatedAt", cfg.updatedAt)
            put("fields", buildJsonArray {
                for (key in all) {
                    val runtime = key in AutomationSetupRules.RUNTIME_TOKENS
                    val isFilled = !runtime && !filled[key].isNullOrEmpty()
                    add(buildJsonObject {
                        put("key", key)
                        put("runtime", runtime)
                        put("filled", isFilled)
                        put("value", if (isFilled) filled[key] ?: "" else "")
                    })
                }
            })
            put("missing", stringArray(missing))
            put("pending", stringArray(pending))
            put("invalidParams", invalidParamsJson(sanitized.invalid))
            put("note", AutomationSetupRules.note(lang))
        }
    }

    private fun validationError(
        tpl: AutomationTemplate,
        errors: List<AutomationSetupRules.ParamError>,
        lang: String
    ): String {
        val editable = AutomationSetupRules.editablePlaceholders(tpl)
        val available = editable.joinToString(", ").ifEmpty { if (lang == "en") "none" else "无" }
        val parts = errors.map { e ->
            when (e.code) {
                "bad_key_format" -> if (lang == "en") {
                    "invalid parameter key format: ${e.key} (use uppercase letters, digits and underscore, starting with a letter)"
                } else {
                    "参数键格式非法：${e.key}（只允许大写字母、数字和下划线，且以字母开头）"
                }
                "runtime_key" -> if (lang == "en") {
                    "parameter key ${e.key} is a runtime placeholder filled automatically and cannot be configured"
                } else {
                    "参数键 ${e.key} 是运行时占位符，由工具自动填入，不可配置"
                }
                "unknown_key" -> if (lang == "en") {
                    "unknown parameter key ${e.key} for template ${tpl.id} (available: $available)"
                } else {
                    "参数键 ${e.key} 不属于模板 ${tpl.id}（可用：$available）"
                }
                "too_long" -> if (lang == "en") {
                    "parameter value too long: ${e.key} (max ${AutomationSetupRules.MAX_VALUE_LENGTH} characters)"
                } else {
                    "参数值过长：${e.key}（最多 ${AutomationSetupRules.MAX_VALUE_LENGTH} 字符）"
                }
                "bad_chars" -> if (lang == "en") {
                    "parameter value contains forbidden characters: ${e.key} (no < > ' \" \\ ` \$ or control characters)"
                } else {
                    "参数值含禁用字符：${e.key}（禁止 < > ' \" \\ ` \$ 和控制字符）"
                }
                else -> e.code
            }
        }
        return "ERROR: " + parts.joinToString("; ")
    }

    /**
     * enabled 参数读取，与 web `readEnabledArg` 对齐：
     * 仅 JSON boolean 或非空白字符串 "true"/"1"（忽略大小写）；数字/数组/对象/空白/null 一律视为缺省。
     */
    private fun readEnabledArg(args: JsonObject): Boolean? {
        val el = args["enabled"] ?: return null
        if (el is JsonNull || el !is JsonPrimitive) return null
        if (el.isString) {
            val s = AutomationSetupRules.trimWs(el.content)
            if (s.isEmpty()) return null
            return s.lowercase(Locale.ROOT) == "true" || s == "1"
        }
        return el.booleanOrNull
    }

    private fun handleSet(tpl: AutomationTemplate, args: JsonObject, lang: String): String {
        // 取原始 JSON 元素：只有缺省 / JSON null / 字符串才继续；非字符串（数字/布尔/数组/对象）与 web 一致报错，
        // 不能像 rawStrArg 那样混同为缺省（否则会静默写入并启用配置）。
        val paramsElement = args["params_json"]
        val rawParamsJson: String? = when {
            paramsElement == null || paramsElement is JsonNull -> null
            paramsElement is JsonPrimitive && paramsElement.isString -> paramsElement.content
            else -> return localizedError(
                lang,
                "params_json 必须是 JSON 对象字符串（{\"KEY\":\"value\"}）",
                "params_json must be a JSON object string ({\"KEY\":\"value\"})"
            )
        }
        val inputParams: Map<String, String>
        if (rawParamsJson == null || AutomationSetupRules.trimWs(rawParamsJson).isEmpty()) {
            inputParams = emptyMap()
        } else {
            // 与 web JSON.parse 同口径：严格 JSON 词法（拒绝未加引号键/值）
            val parsed = AutomationSetupRules.parseStrictJsonObject(rawParamsJson)
            if (parsed == null) {
                return localizedError(
                    lang,
                    "params_json 必须是 JSON 对象字符串（{\"KEY\":\"value\"}）",
                    "params_json must be a JSON object string ({\"KEY\":\"value\"})"
                )
            }
            val map = LinkedHashMap<String, String>()
            for ((k, v) in parsed) {
                if (v !is JsonPrimitive || !v.isString) {
                    return localizedError(
                        lang,
                        "params_json 的所有值必须是字符串（键：$k）",
                        "all params_json values must be strings (key: $k)"
                    )
                }
                map[k] = v.content
            }
            inputParams = map
        }
        val validation = AutomationSetupRules.validateParams(tpl, inputParams)
        if (!validation.ok) return validationError(tpl, validation.errors, lang)
        val existing = readConfig(tpl.id)
        val sanitizedExisting = AutomationSetupRules.sanitizeFilledParams(tpl, existing.params)
        val merged = LinkedHashMap<String, String>()
        for ((key, value) in sanitizedExisting.filled) {
            merged[key] = value
        }
        for ((key, value) in validation.normalized) {
            if (value.isEmpty()) merged.remove(key) else merged[key] = value
        }
        val enabled = readEnabledArg(args) ?: existing.enabled
        val cfg = AutomationSetupRules.AutomationConfig(
            enabled = enabled,
            params = merged,
            updatedAt = now()
        )
        writeConfig(tpl.id, cfg)
        return withStatus(detailJson(tpl, cfg, lang), "saved").toString()
    }

    private fun updateEnabled(tpl: AutomationTemplate, enabled: Boolean, status: String, lang: String): String {
        val existing = readConfig(tpl.id)
        val cfg = existing.copy(enabled = enabled, updatedAt = now())
        writeConfig(tpl.id, cfg)
        return withStatus(detailJson(tpl, cfg, lang), status).toString()
    }

    private fun previewJson(tpl: AutomationTemplate, lang: String): String {
        val cfg = readConfig(tpl.id)
        val sanitized = AutomationSetupRules.sanitizeFilledParams(tpl, cfg.params)
        if (sanitized.invalid.isNotEmpty()) {
            val message = AutomationSetupRules.invalidStoredParamsMessage(sanitized.invalid, lang)
            return localizedError(lang, message, message)
        }
        val applied = AutomationSetupRules.applyAutomationParams(tpl, sanitized.filled, lang)
        if (applied.error != null) return localizedError(lang, applied.error, applied.error)
        return buildJsonObject {
            put("id", tpl.id)
            put("title", AutomationCatalog.localized(tpl.title, lang))
            put("enabled", cfg.enabled)
            put("missing", stringArray(applied.missing))
            put("runtime", stringArray(applied.runtime))
            put("steps", buildJsonArray {
                for (step in applied.steps) {
                    add(buildJsonObject {
                        put("tool", step.tool)
                        put("args", step.args)
                        put("pending", stringArray(step.pending))
                    })
                }
            })
            put("invalidParams", invalidParamsJson(sanitized.invalid))
            put("note", AutomationSetupRules.note(lang))
        }.toString()
    }

    private fun withStatus(obj: JsonObject, status: String): JsonObject =
        JsonObject(obj.toMutableMap().also { it["status"] = JsonPrimitive(status) })

    private fun readConfig(id: String): AutomationSetupRules.AutomationConfig {
        val element = runCatching { store.get(AutomationSetupRules.NAMESPACE, id) }.getOrNull()
            ?: return AutomationSetupRules.defaultConfig()
        val raw = when (element) {
            is JsonPrimitive -> if (element.isString) element.content else element.toString()
            else -> element.toString()
        }
        return AutomationSetupRules.parseAutomationConfig(raw)
    }

    private fun writeConfig(id: String, cfg: AutomationSetupRules.AutomationConfig) {
        val element = Json.parseToJsonElement(AutomationSetupRules.encodeAutomationConfig(cfg))
        store.set(AutomationSetupRules.NAMESPACE, id, element)
    }
}
