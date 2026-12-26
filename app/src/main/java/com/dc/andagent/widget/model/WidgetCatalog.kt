package com.dc.andagent.widget.model

import android.content.Context
import com.dc.andagent.i18n.Lang
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

data class WidgetTemplate(
    val id: String,
    val name: String,
    val summary: String,
    val category: String,
    val specJson: String
)

/**
 * Single source of truth for the WidgetSpec v3 model description and built-in templates.
 * Both catalog.json and templates.json live in app assets and are shared with the web UI.
 */
object WidgetCatalog {
    private data class RawTemplate(
        val id: String,
        val name: JsonElement?,
        val summary: JsonElement?,
        val category: String,
        val specJson: String
    )

    private data class Cache(
        val catalog: JsonObject?,
        val rawTemplates: List<RawTemplate>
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

    private fun build(context: Context): Cache {
        val catalog = runCatching {
            val raw = readAsset(context, "widget/catalog.json")
            SpecCodec.json.parseToJsonElement(raw) as? JsonObject
        }.getOrNull()

        val templates = runCatching {
            val raw = readAsset(context, "widget/templates.json")
            val root = SpecCodec.json.parseToJsonElement(raw) as? JsonObject
            val array = root?.get("templates") as? JsonArray ?: return@runCatching emptyList()
            array.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.content?.trim().orEmpty()
                if (id.isEmpty()) return@mapNotNull null
                val specElement = obj["spec"] ?: return@mapNotNull null
                val rawSpec = SpecCodec.json.encodeToString(JsonElement.serializer(), specElement)
                val decoded = runCatching { SpecCodec.decode(rawSpec) }.getOrNull() ?: return@mapNotNull null
                RawTemplate(
                    id = id,
                    name = obj["name"],
                    summary = obj["summary"],
                    category = (obj["category"] as? JsonPrimitive)?.content.orEmpty(),
                    specJson = SpecCodec.encode(decoded)
                )
            }
        }.getOrDefault(emptyList())

        return Cache(catalog, templates)
    }

    private fun uiLang(): String = if (Lang.isZh()) "zh" else "en"

    private fun normalizedLang(lang: String): String =
        if (lang.lowercase(Locale.ROOT).startsWith("zh")) "zh" else "en"

    private fun localized(element: JsonElement?, lang: String): String {
        val obj = element as? JsonObject
        if (obj != null) {
            val primaryKey = normalizedLang(lang)
            val fallbackKey = if (primaryKey == "zh") "en" else "zh"
            val primary = (obj[primaryKey] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val fallback = (obj[fallbackKey] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return primary?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() } ?: ""
        }
        return (element as? JsonPrimitive)?.content ?: ""
    }

    fun catalog(context: Context): JsonObject? = load(context).catalog

    fun templates(context: Context): List<WidgetTemplate> {
        val lang = uiLang()
        return load(context).rawTemplates.map { raw ->
            WidgetTemplate(
                id = raw.id,
                name = localized(raw.name, lang),
                summary = localized(raw.summary, lang),
                category = raw.category,
                specJson = raw.specJson
            )
        }
    }

    fun find(context: Context, id: String): WidgetTemplate? {
        val key = id.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return null
        val lang = uiLang()
        val raw = load(context).rawTemplates.firstOrNull { it.id.lowercase(Locale.ROOT) == key } ?: return null
        return WidgetTemplate(
            id = raw.id,
            name = localized(raw.name, lang),
            summary = localized(raw.summary, lang),
            category = raw.category,
            specJson = raw.specJson
        )
    }

    fun catalogText(context: Context, lang: String = uiLang()): String {
        val l = normalizedLang(lang)
        val c = catalog(context) ?: return "WidgetSpec v3 catalog"
        val lines = mutableListOf<String>()
        lines += "WidgetSpec v3 catalog"
        (c["limits"] as? JsonObject)?.let { limits ->
            fun n(key: String): String = (limits[key] as? JsonPrimitive)?.content ?: "0"
            fun range(key: String): String {
                val arr = limits[key] as? JsonArray
                val a = (arr?.getOrNull(0) as? JsonPrimitive)?.content ?: "0"
                val b = (arr?.getOrNull(1) as? JsonPrimitive)?.content ?: "0"
                return "$a..$b"
            }
            fun upper(key: String): String {
                val arr = limits[key] as? JsonArray
                return (arr?.getOrNull(1) as? JsonPrimitive)?.content ?: "0"
            }
            lines += "limits: nodes<=${n("maxNodes")} depth<=${n("maxDepth")} sources<=${n("maxSources")} " +
                "json<=${n("maxJsonBytes")}B text<=${n("maxTextChars")} value<=${n("maxValueChars")} " +
                "script<=${n("maxScriptChars")} fields<=${n("maxSourceFields")} click<=${n("maxClickChars")} " +
                "padding<=${upper("padding")} nodePadding<=${upper("nodePadding")} " +
                "textSize=${range("textSize")} maxLines=${range("maxLines")} spacing=${range("spacing")} " +
                "progress=${range("progress")} nodeHeight=${range("nodeHeight")} name=${range("nameChars")}"
        }
        (c["spec"] as? JsonObject)?.get("schema")?.let { schema ->
            lines += "spec: $schema"
        }
        val rootObj = c["root"] as? JsonObject
        val rootAllowed = (rootObj?.get("allowed") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("COLUMN", "ROW")
        val rootNote = localized(rootObj?.get("note"), l)
        lines += "root: ${rootAllowed.joinToString("|")} — $rootNote"
        (c["nodes"] as? JsonObject)?.let { nodes ->
            lines += "nodes:"
            for ((name, element) in nodes) {
                val obj = element as? JsonObject
                val schema = obj?.get("schema") ?: continue
                lines += "$name: $schema — ${localized(obj["note"], l)}"
            }
        }
        (c["bindings"] as? JsonObject)?.let { bindings ->
            val parts = bindings.map { (name, element) ->
                val obj = element as? JsonObject
                val suffix = when (name) {
                    "COUNTDOWN" -> " needs targetDate=YYYY-MM-DD"
                    "DATA" -> " needs source+field (+fallback)"
                    else -> ""
                }
                "$name$suffix — ${localized(obj?.get("note"), l)}"
            }
            lines += "bindings: ${parts.joinToString("; ")}"
        }
        (c["sources"] as? JsonObject)?.let { sources ->
            val parts = sources.map { (name, element) ->
                val obj = element as? JsonObject
                val schema = obj?.get("schema")?.toString() ?: "{}"
                "$name: $schema — ${localized(obj?.get("note"), l)}"
            }
            lines += "sources: ${parts.joinToString("; ")}"
        }
        (c["visibleIf"] as? JsonObject)?.get("schema")?.let { schema ->
            lines += "visibleIf: $schema"
        }
        (c["deviceFacts"] as? JsonObject)?.let { facts ->
            val parts = facts.map { (name, element) ->
                val fields = (element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
                "$name=${fields.joinToString(",")}"
            }
            lines += "deviceFacts: ${parts.joinToString("; ")}"
        }
        (c["rules"] as? JsonArray)?.let { rules ->
            lines += "rules:"
            for (rule in rules) lines += "- ${localized(rule, l)}"
        }
        return lines.joinToString("\n")
    }

    fun templateIndexText(context: Context, lang: String = uiLang()): String {
        val l = normalizedLang(lang)
        val raw = load(context).rawTemplates
        val header = if (l == "zh") {
            "内置模板共 ${raw.size} 个（widget_generate({template:\"<id>\"}) 获取完整 JSON）："
        } else {
            "Built-in templates (${raw.size}) — call widget_generate({template:\"<id>\"}) for full JSON:"
        }
        val lines = mutableListOf(header)
        val sep = if (l == "zh") "：" else ": "
        for (t in raw) {
            lines += "- ${t.id} — ${localized(t.name, l)}$sep${localized(t.summary, l)}"
        }
        return lines.joinToString("\n")
    }
}
