package com.dc.andagent.tools

import android.content.Context
import com.dc.andagent.i18n.Lang
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/** R119①: 感知自动化联动模板（单一事实源 assets/automation/templates.json）。 */
data class AutomationTemplateStep(
    val tool: String,
    val args: String,
    val note: JsonElement?
)

data class AutomationTemplate(
    val id: String,
    val category: String,
    val title: JsonElement?,
    val summary: JsonElement?,
    val triggerType: String,
    val triggerDetail: JsonElement?,
    val steps: List<AutomationTemplateStep>,
    val tools: List<String>,
    val permissions: List<String>,
    val requiresNotes: JsonElement?,
    val runtime: String,
    val boundary: JsonElement?
)

data class AutomationDocument(
    val version: Int,
    val templates: List<AutomationTemplate>
)

/**
 * R119①: 纯 JVM 规则（语言/id 归一化 + JSON 结构校验/健壮解析），不做 Android IO。
 */
object AutomationTemplateRules {
    const val ASSET_PATH = "automation/templates.json"
    val ALLOWED_RUNTIMES = setOf("semi_auto", "poll_only")
    val ALLOWED_TRIGGER_TYPES = setOf("sys_event", "cron_poll")
    private const val ANDROID_PERMISSION_PREFIX = "android.permission."

    /** zh-CN → zh、en-US → en；空/未知回退到 [fallback]（同样归一化，默认 zh）。 */
    fun normalizeLang(raw: String?, fallback: String = "zh"): String {
        val value = AutomationSetupRules.trimWs(raw ?: "").lowercase(Locale.ROOT)
        return when {
            value.startsWith("zh") -> "zh"
            value.startsWith("en") -> "en"
            else -> {
                val fb = AutomationSetupRules.trimWs(fallback).lowercase(Locale.ROOT)
                if (fb.startsWith("en")) "en" else "zh"
            }
        }
    }

    /** 模板 id 归一化：trim + lowercase。 */
    fun normalizeId(raw: String?): String =
        AutomationSetupRules.trimWs(raw ?: "").lowercase(Locale.ROOT)

    fun parseDocument(raw: String): AutomationDocument {
        val root = try {
            Json.parseToJsonElement(raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("模板 JSON 解析失败：${e.message ?: e.javaClass.simpleName}")
        } as? JsonObject ?: throw IllegalArgumentException("模板 JSON 顶层必须为对象")

        val version = (root["version"] as? JsonPrimitive)?.content?.toIntOrNull()
            ?: throw IllegalArgumentException("模板 JSON 缺少整数 version")
        val array = root["templates"] as? JsonArray
            ?: throw IllegalArgumentException("模板 JSON 缺少 templates 数组")
        if (array.isEmpty()) throw IllegalArgumentException("模板 JSON 的 templates 不能为空")

        val seen = mutableSetOf<String>()
        val templates = array.mapIndexed { index, element ->
            val where = "templates[$index]"
            val obj = element as? JsonObject ?: throw IllegalArgumentException("$where 必须为对象")
            val id = obj.strField("id", where)
            val key = normalizeId(id)
            if (key.isEmpty()) throw IllegalArgumentException("$where.id 不能为空")
            if (!seen.add(key)) throw IllegalArgumentException("$where id 重复：$id")

            val category = obj.strField("category", where)
            val title = obj.localizedField("title", where)
            val summary = obj.localizedField("summary", where)

            val trigger = obj.objField("trigger", where)
            val triggerType = trigger.strField("type", "$where.trigger")
            if (triggerType !in ALLOWED_TRIGGER_TYPES) {
                throw IllegalArgumentException("$where.trigger.type 非法：$triggerType（只允许 ${ALLOWED_TRIGGER_TYPES.joinToString("/")}）")
            }
            val triggerDetail = trigger.localizedField("detail", "$where.trigger")

            val stepsArray = obj["steps"] as? JsonArray
                ?: throw IllegalArgumentException("$where 缺少 steps 数组")
            if (stepsArray.isEmpty()) throw IllegalArgumentException("$where.steps 不能为空")
            val steps = stepsArray.mapIndexed { si, se ->
                val sw = "$where.steps[$si]"
                val so = se as? JsonObject ?: throw IllegalArgumentException("$sw 必须为对象")
                val tool = so.strField("tool", sw)
                val args = so.strField("args", sw)
                val parsedArgs = try {
                    Json.parseToJsonElement(args)
                } catch (e: Exception) {
                    throw IllegalArgumentException("$sw.args 不是合法 JSON：${e.message ?: e.javaClass.simpleName}")
                }
                if (parsedArgs !is JsonObject) {
                    throw IllegalArgumentException("$sw.args 必须为 JSON 对象")
                }
                val note = so.localizedField("note", sw)
                AutomationTemplateStep(tool = tool, args = args, note = note)
            }

            val toolsArray = obj["tools"] as? JsonArray
                ?: throw IllegalArgumentException("$where 缺少 tools 数组")
            val tools = toolsArray.mapIndexed { ti, te ->
                val t = (te as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                if (t.isEmpty()) throw IllegalArgumentException("$where.tools[$ti] 必须为非空字符串")
                t
            }
            if (tools.isEmpty()) throw IllegalArgumentException("$where.tools 不能为空")
            val missingTools = steps.map { it.tool }.filter { it !in tools }
            if (missingTools.isNotEmpty()) {
                throw IllegalArgumentException("$where.tools 未覆盖步骤工具：${missingTools.joinToString(", ")}")
            }

            val requires = obj.objField("requires", where)
            val permissionsArray = requires["permissions"] as? JsonArray
                ?: throw IllegalArgumentException("$where.requires 缺少 permissions 数组")
            val permissions = permissionsArray.mapIndexed { pi, pe ->
                val p = (pe as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                if (p.isEmpty()) throw IllegalArgumentException("$where.requires.permissions[$pi] 必须为非空字符串")
                if (!p.startsWith(ANDROID_PERMISSION_PREFIX)) {
                    throw IllegalArgumentException("$where.requires.permissions[$pi] 必须以 $ANDROID_PERMISSION_PREFIX 开头：$p")
                }
                p
            }
            val requiresNotes = requires.localizedField("notes", "$where.requires")

            val runtime = obj.strField("runtime", where)
            if (runtime !in ALLOWED_RUNTIMES) {
                throw IllegalArgumentException("$where.runtime 非法：$runtime（只允许 ${ALLOWED_RUNTIMES.joinToString("/")}）")
            }
            val boundary = obj.localizedField("boundary", where)

            AutomationTemplate(
                id = id,
                category = category,
                title = title,
                summary = summary,
                triggerType = triggerType,
                triggerDetail = triggerDetail,
                steps = steps,
                tools = tools,
                permissions = permissions,
                requiresNotes = requiresNotes,
                runtime = runtime,
                boundary = boundary
            )
        }
        return AutomationDocument(version = version, templates = templates)
    }

    private fun JsonObject.strField(key: String, where: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("$where 缺少非空字符串字段 $key")

    private fun JsonObject.objField(key: String, where: String): JsonObject =
        this[key] as? JsonObject ?: throw IllegalArgumentException("$where 缺少对象字段 $key")

    private fun JsonObject.localizedField(key: String, where: String): JsonElement {
        val obj = this[key] as? JsonObject ?: throw IllegalArgumentException("$where 缺少本地化字段 $key")
        val zh = (obj["zh"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val en = (obj["en"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (zh.isNullOrBlank() || en.isNullOrBlank()) {
            throw IllegalArgumentException("$where.$key 需要非空的 zh/en 文本")
        }
        return obj
    }
}

/**
 * R119①: 联动模板目录。单一事实源为 assets/automation/templates.json；
 * 资产读取与解析结果缓存（@Volatile + synchronized），语言在调用时解析，
 * 因此中英文切换即时生效（不缓存语言结果）。
 */
object AutomationCatalog {
    private data class Cache(
        val document: AutomationDocument?,
        val error: String?
    )

    @Volatile
    private var cache: Cache? = null

    private fun load(context: Context): Cache {
        cache?.let { return it }
        return synchronized(this) {
            cache ?: build(context).also { cache = it }
        }
    }

    private fun readAsset(context: Context, path: String): String {
        val app = context.applicationContext ?: context
        return app.assets.open(path).bufferedReader().use { it.readText() }
    }

    private fun build(context: Context): Cache = try {
        val raw = readAsset(context, AutomationTemplateRules.ASSET_PATH)
        Cache(AutomationTemplateRules.parseDocument(raw), null)
    } catch (e: Throwable) {
        Cache(null, e.message ?: e.javaClass.simpleName)
    }

    private fun document(context: Context, lang: String = uiLang()): AutomationDocument {
        val c = load(context)
        val fallback = if (resolveLang(lang) == "en") "Templates unavailable" else "模板资产不可用"
        return c.document ?: throw IllegalStateException(c.error ?: fallback)
    }

    fun uiLang(): String = if (Lang.isZh()) "zh" else "en"

    fun resolveLang(lang: String?): String = AutomationTemplateRules.normalizeLang(lang, uiLang())

    fun localized(element: JsonElement?, lang: String): String {
        val l = resolveLang(lang)
        val obj = element as? JsonObject
        if (obj != null) {
            val fallbackKey = if (l == "zh") "en" else "zh"
            val primary = (obj[l] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val fallback = (obj[fallbackKey] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return primary?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() } ?: ""
        }
        return (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
    }

    fun ids(context: Context): List<String> = document(context).templates.map { it.id }

    fun findRaw(context: Context, id: String, lang: String = uiLang()): AutomationTemplate? {
        val key = AutomationTemplateRules.normalizeId(id)
        if (key.isEmpty()) return null
        return document(context, lang).templates.firstOrNull {
            AutomationTemplateRules.normalizeId(it.id) == key
        }
    }

    private fun requiresSummary(t: AutomationTemplate, lang: String): String =
        t.permissions.joinToString(", ").ifBlank { localized(t.requiresNotes, lang) }

    fun listJson(context: Context, lang: String = uiLang()): String {
        val l = resolveLang(lang)
        val doc = document(context)
        val templates = doc.templates.map { t ->
            buildJsonObject {
                put("id", t.id)
                put("title", localized(t.title, l))
                put("summary", localized(t.summary, l))
                put("trigger", localized(t.triggerDetail, l))
                put("tools", JsonArray(t.tools.map { JsonPrimitive(it) }))
                put("runtime", t.runtime)
                put("requires", requiresSummary(t, l))
            }
        }
        val note = if (l == "zh") {
            "以上为模板摘要；action=detail 传 id 可获取完整 steps。模板只读、不会自动执行，需按 steps 逐个调用真实工具并提醒用户确认。"
        } else {
            "Summary only; call action=detail with an id for full steps. Templates are read-only and never execute automatically; follow the steps with real tools and ask the user to confirm."
        }
        return buildJsonObject {
            put("count", doc.templates.size)
            put("templates", JsonArray(templates))
            put("note", note)
        }.toString()
    }

    fun detailJson(context: Context, id: String, lang: String = uiLang()): String? {
        val l = resolveLang(lang)
        val t = findRaw(context, id, l) ?: return null
        return buildJsonObject {
            put("id", t.id)
            put("title", localized(t.title, l))
            put("summary", localized(t.summary, l))
            put("trigger", buildJsonObject {
                put("type", t.triggerType)
                put("detail", localized(t.triggerDetail, l))
            })
            put("steps", buildJsonArray {
                for (s in t.steps) add(buildJsonObject {
                    put("tool", s.tool)
                    put("args", s.args)
                    put("note", localized(s.note, l))
                })
            })
            put("tools", JsonArray(t.tools.map { JsonPrimitive(it) }))
            put("requires", buildJsonObject {
                put("permissions", JsonArray(t.permissions.map { JsonPrimitive(it) }))
                put("notes", localized(t.requiresNotes, l))
            })
            put("runtime", t.runtime)
            put("boundary", localized(t.boundary, l))
        }.toString()
    }
}

/**
 * R119①: 只读目录工具（非 destructive）。不自动执行任何模板。
 */
class AutomationTemplatesTool(private val context: Context) : Tool {
    override val name = "automation_templates"

    override val description =
        "只读列出或查看 4 个开箱即用的感知自动化联动模板：wifi_home_backup（连家 WiFi→备份到 NAS）、" +
            "charger_night_backup（充电→夜间备份）、new_photo_archive（新照片→归档压缩）、" +
            "meeting_dnd（会议日历→自动勿扰）。action=list（默认）返回摘要，action=detail 传 id 获取完整 steps；" +
            "模板只读、不会自动执行，需按 steps 逐个调用真实工具并提醒用户确认。" +
            "诚实边界：sys_triggers 只落事件、不自动执行；设备无系统级日历/相册监听，消费侧靠 cron 定时脚本轮询" +
            "（live 脚本执行预算为 500ms（外层等待 1500ms），不适合 ssh_upload 等重活）。"

    override val parameters = schemaOf(
        "action" to strParam("list（默认）或 detail"),
        "id" to strParam("action=detail 时必填：模板 id，不区分大小写，trim 后匹配"),
        "lang" to strParam("zh 或 en，缺省用当前界面语言")
    )

    override suspend fun execute(args: JsonObject): String {
        // R119② 必修（二轮）: 直接取原始字符串，判空/归一化统一用显式 trimWs，与 web 侧一致。
        val rawAction = args.rawStrArg("action")
        val action = AutomationSetupRules.trimWs(rawAction ?: "").lowercase(Locale.ROOT).ifEmpty { "list" }
        val lang = AutomationCatalog.resolveLang(args.rawStrArg("lang"))
        return when (action) {
            "list" -> runCatching {
                AutomationCatalog.listJson(context, lang)
            }.getOrElse {
                if (lang == "en") "ERROR: Templates unavailable"
                else "ERROR: ${it.message ?: it.javaClass.simpleName}"
            }
            "detail" -> runCatching {
                val rawId = args.rawStrArg("id")
                val ids = AutomationCatalog.ids(context)
                val available = ids.joinToString(", ")
                if (rawId == null || AutomationSetupRules.trimWs(rawId).isEmpty()) {
                    return@runCatching if (lang == "en") {
                        "ERROR: action=detail requires id (available: $available)"
                    } else {
                        "ERROR: action=detail 需要 id（可用：$available）"
                    }
                }
                AutomationCatalog.detailJson(context, rawId, lang)
                    ?: if (lang == "en") {
                        "ERROR: unknown template id=$rawId; available: $available"
                    } else {
                        "ERROR: 未知模板 id=$rawId；可用：$available"
                    }
            }.getOrElse {
                if (lang == "en") "ERROR: Templates unavailable"
                else "ERROR: ${it.message ?: it.javaClass.simpleName}"
            }
            else -> if (lang == "en") {
                "ERROR: action must be list or detail (got: ${rawAction ?: ""})"
            } else {
                "ERROR: action 只能为 list 或 detail（收到：${rawAction ?: ""}）"
            }
        }
    }
}
