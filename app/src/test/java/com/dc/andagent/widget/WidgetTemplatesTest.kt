package com.dc.andagent.widget

import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.dc.andagent.R
import com.dc.andagent.i18n.Lang
import com.dc.andagent.widget.model.Binding
import com.dc.andagent.widget.model.NodeType
import com.dc.andagent.widget.model.SourceType
import com.dc.andagent.widget.model.SpecCodec
import com.dc.andagent.widget.model.SystemProvider
import com.dc.andagent.widget.model.WidgetCatalog
import com.dc.andagent.widget.model.WidgetNode
import com.dc.andagent.widget.model.WidgetNodeRules
import com.dc.andagent.widget.model.WidgetSpec
import com.dc.andagent.widget.data.SystemSources
import com.dc.andagent.widget.render.WidgetRenderer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetTemplatesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val expectedIds = listOf("clock", "battery", "weather", "agenda", "sysmon", "countdown", "steps", "trend", "storage", "network")

    private fun templatesJson(): JsonObject =
        SpecCodec.json.parseToJsonElement(File("src/main/assets/widget/templates.json").readText()) as JsonObject

    private fun catalogJson(): JsonObject =
        SpecCodec.json.parseToJsonElement(File("src/main/assets/widget/catalog.json").readText()) as JsonObject

    private fun templateObjects(): List<JsonObject> =
        (templatesJson()["templates"] as JsonArray).map { it as JsonObject }

    private fun specOf(obj: JsonObject): WidgetSpec =
        SpecCodec.decode(SpecCodec.json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), obj["spec"]!!))

    private fun nodeCount(node: WidgetNode): Int = 1 + node.children.sumOf { nodeCount(it) }

    private fun maxDepth(node: WidgetNode, depth: Int = 1): Int =
        maxOf(depth, node.children.maxOfOrNull { maxDepth(it, depth + 1) } ?: depth)

    private fun allNodes(node: WidgetNode): List<WidgetNode> = listOf(node) + node.children.flatMap { allNodes(it) }

    private fun localizedField(obj: JsonObject, key: String, lang: String): String {
        val value = obj[key] as? JsonObject ?: return ""
        return (value[lang] as? JsonPrimitive)?.content ?: ""
    }

    private fun templateById(id: String): JsonObject =
        templateObjects().first { (it["id"] as JsonPrimitive).content == id }

    private fun <T : View> collectNodes(view: View, cls: Class<T>, out: MutableList<T>) {
        if (cls.isInstance(view) && view.id == R.id.node) out += cls.cast(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectNodes(view.getChildAt(i), cls, out)
        }
    }

    private fun renderView(spec: WidgetSpec, preview: Boolean): View {
        val views = WidgetRenderer.render(context, spec, null, 0, 320f, 200f, preview = preview)
        return views.apply(context, FrameLayout(context))
    }

    @Test fun templatesHaveTenConventionalUniqueIdsAndMetadata() {
        val templates = templateObjects()
        assertEquals(10, templates.size)
        val ids = templates.map { (it["id"] as JsonPrimitive).content }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(expectedIds, ids)
        for (t in templates) {
            val id = (t["id"] as JsonPrimitive).content
            assertTrue("$id name.zh", localizedField(t, "name", "zh").isNotBlank())
            assertTrue("$id name.en", localizedField(t, "name", "en").isNotBlank())
            assertTrue("$id summary.zh", localizedField(t, "summary", "zh").isNotBlank())
            assertTrue("$id summary.en", localizedField(t, "summary", "en").isNotBlank())
            assertTrue((t["category"] as? JsonPrimitive)?.content?.isNotBlank() == true)
            assertTrue(t["spec"] is JsonObject)
        }
    }

    @Test fun everyTemplateDecodesAndRespectsLimitsAndSamples() {
        val fieldKey = Regex("[A-Za-z][A-Za-z0-9_]{0,31}")
        for (t in templateObjects()) {
            val id = (t["id"] as JsonPrimitive).content
            val spec = specOf(t)
            assertTrue("$id node limit", nodeCount(spec.root) <= 40)
            assertTrue("$id depth limit", maxDepth(spec.root) <= 6)
            assertTrue("$id node count 6..16", nodeCount(spec.root) in 6..16)
            assertTrue("$id depth limit 3", maxDepth(spec.root) <= 3)
            val sources = spec.data?.sources.orEmpty()
            assertTrue("$id sources 2..4", sources.size in 2..4)
            assertTrue("$id source limit", sources.size <= 8)
            for ((name, source) in sources) {
                assertTrue("$id source $name sample non-empty", source.sample.isNotEmpty())
                assertTrue("$id source $name sample >=2 fields", source.sample.size >= 2)
                for (key in source.sample.keys) {
                    assertTrue("$id source $name sample key $key", fieldKey.matches(key))
                }
            }
            fun fieldKeys(sourceName: String): Set<String> {
                val source = sources[sourceName]
                assertNotNull("$id undefined source $sourceName", source)
                return source?.sample?.keys.orEmpty() +
                    source?.value?.keys.orEmpty() +
                    source?.fallback?.keys.orEmpty()
            }
            for (node in allNodes(spec.root)) {
                if (node.binding == Binding.DATA) {
                    val sourceName = node.source
                    assertNotNull("$id DATA node missing source", sourceName)
                    val field = node.field
                    assertNotNull("$id DATA node missing field", field)
                    val keys = fieldKeys(sourceName!!)
                    assertTrue("$id DATA field $sourceName.$field not in source keys", keys.contains(field!!))
                }
                node.visibleIf?.let { rule ->
                    val keys = fieldKeys(rule.source)
                    assertTrue("$id visibleIf field ${rule.source}.${rule.field} not in source keys", keys.contains(rule.field))
                }
            }
            if (id == "network") {
                assertTrue("network template must not declare HTTP sources", sources.values.none { it.type == SourceType.HTTP })
            }
        }
    }

    @Test fun templateImagesUseDecodableDrawableAndStayVisibleInPreview() {
        val clockSpec = specOf(templateById("clock"))
        val clockImages = mutableListOf<ImageView>()
        collectNodes(renderView(clockSpec, preview = true), ImageView::class.java, clockImages)
        val clockImage = clockImages.firstOrNull {
            it.visibility == View.VISIBLE && (it.contentDescription?.toString() == "图片" || !it.contentDescription.isNullOrBlank())
        }
        assertNotNull("clock image node", clockImage)
        val clockDrawable = clockImage!!.drawable
        assertNotNull("clock image drawable", clockDrawable)
        assertTrue("clock image drawable is BitmapDrawable", clockDrawable is BitmapDrawable)
        val clockBitmap = (clockDrawable as BitmapDrawable).bitmap
        assertTrue("clock image bitmap", clockBitmap != null && clockBitmap.width > 0 && clockBitmap.height > 0)

        // Without samples the literal IMAGE is still rendered (binding LITERAL, not data-driven).
        val noPreviewImages = mutableListOf<ImageView>()
        collectNodes(renderView(clockSpec, preview = false), ImageView::class.java, noPreviewImages)
        val literalImage = noPreviewImages.firstOrNull { it.contentDescription?.toString() == "图片" }
        assertNotNull("clock literal image in non-preview render", literalImage)
        assertEquals(View.VISIBLE, literalImage!!.visibility)
        assertNotNull("clock literal image drawable in non-preview render", literalImage.drawable)

        val networkSpec = specOf(templateById("network"))
        val networkImages = mutableListOf<ImageView>()
        collectNodes(renderView(networkSpec, preview = true), ImageView::class.java, networkImages)
        val networkImage = networkImages.firstOrNull {
            it.visibility == View.VISIBLE && it.contentDescription?.toString() == "图片"
        }
        assertNotNull("network image node", networkImage)
        val networkDrawable = networkImage!!.drawable
        assertNotNull("network image drawable", networkDrawable)
        assertTrue("network image drawable is BitmapDrawable", networkDrawable is BitmapDrawable)
        val networkBitmap = (networkDrawable as BitmapDrawable).bitmap
        assertTrue("network image bitmap", networkBitmap != null && networkBitmap.width > 0 && networkBitmap.height > 0)
    }

    @Test fun catalogAndTemplatesFollowUiLanguage() {
        val originalMode = Lang.mode()
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
            Lang.setMode(null, "en")
            val enClock = WidgetCatalog.find(context, "clock")
            assertNotNull(enClock)
            assertEquals("Minimal Clock", enClock!!.name)
            assertEquals("Minimal Clock", WidgetCatalog.templates(context).first { it.id == "clock" }.name)
            val enCatalog = WidgetCatalog.catalogText(context)
            assertTrue(enCatalog.contains("Root must be COLUMN or ROW"))
            assertFalse(enCatalog.contains("根节点只能是"))
            assertTrue(WidgetCatalog.templateIndexText(context).contains("Built-in templates"))

            Locale.setDefault(Locale.US)
            Lang.setMode(null, "zh")
            val zhClock = WidgetCatalog.find(context, "clock")
            assertNotNull(zhClock)
            assertEquals("极简时钟", zhClock!!.name)
            assertEquals("极简时钟", WidgetCatalog.templates(context).first { it.id == "clock" }.name)
            val zhCatalog = WidgetCatalog.catalogText(context)
            assertTrue(zhCatalog.contains("根节点只能是 COLUMN 或 ROW"))
            assertFalse(zhCatalog.contains("Root must be COLUMN or ROW"))
            assertTrue(WidgetCatalog.templateIndexText(context).contains("内置模板"))
        } finally {
            Locale.setDefault(originalLocale)
            Lang.setMode(null, originalMode)
        }
    }

    @Test fun widgetGenerateToolMessagesFollowUiLanguage() = runBlocking {
        val original = Lang.mode()
        val tool = WidgetGenerateTool(context)
        try {
            Lang.setMode(null, "en")
            assertEquals(
                "ERROR: Provide only one of spec_json or template, not both",
                tool.execute(buildJsonObject {
                    put("spec_json", JsonPrimitive("{}"))
                    put("template", JsonPrimitive("clock"))
                })
            )
            assertEquals(
                "ERROR: validate_only=true requires spec_json",
                tool.execute(buildJsonObject { put("validate_only", JsonPrimitive("true")) })
            )
            val unknownEn = tool.execute(buildJsonObject { put("template", JsonPrimitive("nope")) })
            assertTrue(unknownEn.startsWith("ERROR: Unknown template nope. Available templates: "))
            val templateEn = tool.execute(buildJsonObject { put("template", JsonPrimitive("clock")) })
            assertTrue(templateEn.endsWith("Edit the JSON as needed, then call widget_save_and_pin({spec_json: ...})"))
            val catalogEn = tool.execute(buildJsonObject { })
            assertTrue(catalogEn.contains("Use this catalog to output a complete WidgetSpec JSON; preview it in a ```widget fence, then call widget_save_and_pin"))

            Lang.setMode(null, "zh")
            assertEquals(
                "ERROR: spec_json 与 template 只能给一个，不能同时传入",
                tool.execute(buildJsonObject {
                    put("spec_json", JsonPrimitive("{}"))
                    put("template", JsonPrimitive("clock"))
                })
            )
            assertEquals(
                "ERROR: validate_only=true 需要同时提供 spec_json",
                tool.execute(buildJsonObject { put("validate_only", JsonPrimitive("true")) })
            )
            val unknownZh = tool.execute(buildJsonObject { put("template", JsonPrimitive("nope")) })
            assertTrue(unknownZh.startsWith("ERROR: 未知模板 nope。可用模板："))
            val templateZh = tool.execute(buildJsonObject { put("template", JsonPrimitive("clock")) })
            assertTrue(templateZh.endsWith("在上面 JSON 基础上按需修改，然后调用 widget_save_and_pin({spec_json: ...})"))
            val catalogZh = tool.execute(buildJsonObject { })
            assertTrue(catalogZh.contains("据此输出完整 WidgetSpec JSON，可先用 ```widget 围栏预览，再 widget_save_and_pin"))
        } finally {
            Lang.setMode(context, original)
        }
    }

    @Test fun everyTemplateRendersWithoutThrowingIncludingHiddenNodes() {
        for (t in templateObjects()) {
            val id = (t["id"] as JsonPrimitive).content
            val spec = specOf(t)
            runCatching {
                val views = WidgetRenderer.render(context, spec, null, 0, 320f, 200f, preview = true)
                views.apply(context, FrameLayout(context))
            }.onFailure { throw AssertionError("$id preview render failed: ${it.message}", it) }
            runCatching {
                // No samples/cache → all visibleIf rules hide nodes that depend on missing fields.
                val views = WidgetRenderer.render(context, spec, null, 0, 320f, 200f, preview = false)
                views.apply(context, FrameLayout(context))
            }.onFailure { throw AssertionError("$id empty-data render failed: ${it.message}", it) }
        }
    }

    @Test fun templatesCoverAllNodeAndSourceTypesAndR89Features() {
        val nodeCounts = mutableMapOf<NodeType, Int>()
        val sourceCounts = mutableMapOf<SourceType, Int>()
        var visibleIfTemplates = 0
        var gaugeTemplates = 0
        var chartTemplates = 0
        for (t in templateObjects()) {
            val spec = specOf(t)
            val nodes = allNodes(spec.root)
            nodes.groupingBy { it.type }.eachCount().forEach { (type, count) ->
                nodeCounts[type] = (nodeCounts[type] ?: 0) + count
            }
            spec.data?.sources?.values?.forEach { source ->
                sourceCounts[source.type] = (sourceCounts[source.type] ?: 0) + 1
            }
            if (nodes.any { it.visibleIf != null }) visibleIfTemplates++
            if (nodes.any { it.type == NodeType.GAUGE }) gaugeTemplates++
            if (nodes.any { it.type == NodeType.CHART }) chartTemplates++
        }
        for (type in NodeType.values()) {
            assertTrue("missing node type $type", (nodeCounts[type] ?: 0) >= 1)
            if (type != NodeType.TEXT && type != NodeType.COLUMN) {
                assertTrue("node type $type < 2 occurrences", (nodeCounts[type] ?: 0) >= 2)
            }
        }
        for (type in SourceType.values()) {
            assertTrue("source type $type < 2 occurrences", (sourceCounts[type] ?: 0) >= 2)
        }
        assertTrue("visibleIf templates", visibleIfTemplates >= 3)
        assertTrue("gauge templates", gaugeTemplates >= 1)
        assertTrue("chart templates", chartTemplates >= 1)
    }

    @Test fun catalogMatchesKotlinEnumsSchemasAndDeviceFacts() {
        val catalog = catalogJson()
        val nodes = catalog["nodes"] as JsonObject
        assertEquals(NodeType.values().map { it.name }.toSet(), nodes.keys)
        val enums = catalog["enums"] as JsonObject
        fun enumList(key: String): List<String> =
            (enums[key] as JsonArray).map { (it as JsonPrimitive).content }
        assertEquals(NodeType.values().map { it.name }, enumList("nodeType"))
        assertEquals(Binding.values().map { it.name }, enumList("binding"))
        assertEquals(SourceType.values().map { it.name }, enumList("sourceType"))
        assertEquals(SystemProvider.values().map { it.name }, enumList("system"))
        assertEquals(WidgetNodeRules.VISIBLE_OPS, enumList("visibleOp").toSet())
        assertEquals(listOf("network", "charging", "batteryNotLow"), enumList("require"))
        assertEquals(listOf("file", "content", "javascript", "data", "blob", "intent", "android.resource", "jar"), enumList("blockedClickSchemes"))

        for ((name, element) in nodes) {
            val schema = (element as JsonObject)["schema"] as JsonObject
            assertEquals("object", (schema["type"] as JsonPrimitive).content)
            val properties = schema["properties"] as JsonObject
            val typeProperty = properties["type"] as JsonObject
            assertEquals(name, (typeProperty["const"] as JsonPrimitive).content)
        }

        val facts = catalog["deviceFacts"] as JsonObject
        assertEquals(SystemProvider.values().map { it.name }, facts.keys.toList())
        val rules = catalog["rules"] as JsonArray
        assertTrue(rules.size >= 8)
        for (rule in rules) {
            val obj = rule as JsonObject
            assertTrue((obj["zh"] as? JsonPrimitive)?.content?.isNotBlank() == true)
            assertTrue((obj["en"] as? JsonPrimitive)?.content?.isNotBlank() == true)
        }
        val sources = catalog["sources"] as JsonObject
        val httpProps = ((sources["HTTP"] as JsonObject)["schema"] as JsonObject)["properties"] as JsonObject
        val headers = httpProps["headers"] as JsonObject
        assertEquals("8", (headers["maxProperties"] as JsonPrimitive).content)
        assertEquals("^[A-Za-z0-9-]{1,64}$", ((headers["propertyNames"] as JsonObject)["pattern"] as JsonPrimitive).content)
        assertEquals("512", ((headers["additionalProperties"] as JsonObject)["maxLength"] as JsonPrimitive).content)
        val httpDepends = httpProps["dependsOn"] as JsonObject
        assertEquals("8", (httpDepends["maxItems"] as JsonPrimitive).content)
        assertEquals("true", (httpDepends["uniqueItems"] as JsonPrimitive).content)
        val scriptProps = (((sources["SCRIPT"] as JsonObject)["schema"] as JsonObject)["properties"] as JsonObject)
        val scriptDepends = scriptProps["dependsOn"] as JsonObject
        assertEquals("8", (scriptDepends["maxItems"] as JsonPrimitive).content)
        assertEquals("true", (scriptDepends["uniqueItems"] as JsonPrimitive).content)
        val staticProps = ((sources["STATIC"] as JsonObject)["schema"] as JsonObject)["properties"] as JsonObject
        val staticValue = staticProps["value"] as JsonObject
        assertEquals("32", (staticValue["maxProperties"] as JsonPrimitive).content)
        assertEquals("1", (staticValue["minProperties"] as JsonPrimitive).content)
        assertEquals("400", ((staticValue["additionalProperties"] as JsonObject)["maxLength"] as JsonPrimitive).content)
        for (type in listOf("STATIC", "HTTP", "SCRIPT", "SYSTEM")) {
            val props = ((sources[type] as JsonObject)["schema"] as JsonObject)["properties"] as JsonObject
            for (key in listOf("value", "sample", "fallback")) {
                val prop = props[key] as? JsonObject ?: continue
                assertEquals("$type.$key maxProperties", "32", (prop["maxProperties"] as JsonPrimitive).content)
                val additional = prop["additionalProperties"] as JsonObject
                assertEquals("$type.$key maxLength", "400", (additional["maxLength"] as JsonPrimitive).content)
            }
        }
        val specSchema = (catalog["spec"] as JsonObject)["schema"] as JsonObject
        val dataSchema = (specSchema["properties"] as JsonObject)["data"] as JsonObject
        val dataSources = (dataSchema["properties"] as JsonObject)["sources"] as JsonObject
        assertEquals("8", (dataSources["maxProperties"] as JsonPrimitive).content)
        assertEquals("^[a-z][a-z0-9_]{0,31}$", ((dataSources["propertyNames"] as JsonObject)["pattern"] as JsonPrimitive).content)
        val zhRules = rules.joinToString("\n") { ((it as JsonObject)["zh"] as JsonPrimitive).content }
        val enRules = rules.joinToString("\n") { ((it as JsonObject)["en"] as JsonPrimitive).content }
        assertTrue(zhRules.contains("dependsOn 最多 8 项"))
        assertTrue(zhRules.contains("headers 最多 8 个"))
        assertTrue(enRules.contains("at most 8 unique entries"))
        assertTrue(enRules.contains("at most 8, names match"))
        val httpNote = (sources["HTTP"] as JsonObject)["note"] as JsonObject
        assertTrue((httpNote["zh"] as JsonPrimitive).content.contains("pick 后的对象所有字段必须是非 null 标量"))
        assertTrue((httpNote["en"] as JsonPrimitive).content.contains("after pick, every field must be a non-null scalar"))

        fun factsOf(provider: String): Set<String> =
            (facts[provider] as JsonArray).map { (it as JsonPrimitive).content }.toSet()

        // Directly compare the permission-free providers with SystemSources.collect.
        for (provider in listOf(SystemProvider.CLOCK, SystemProvider.NETWORK, SystemProvider.LOCALE, SystemProvider.STORAGE)) {
            val actual = SystemSources.collect(context, provider).keys
            assertEquals("deviceFacts.$provider", actual, factsOf(provider.name))
        }
        // Permission-gated providers are checked against their documented/sample key sets.
        assertEquals(setOf("percent", "charging", "status"), factsOf("BATTERY"))
        assertEquals(setOf("date", "steps", "timezone", "note"), factsOf("STEPS_TODAY"))
        assertEquals(setOf("text"), factsOf("DEVICE_INFO"))
        assertEquals(
            setOf("percent", "status", "charging", "plugged", "health", "temperatureC", "voltageV", "technology", "currentMa"),
            factsOf("BATTERY_DETAIL")
        )
    }

    @Test fun catalogTextAndTemplateIndexAreBilingualAndComplete() {
        val zh = WidgetCatalog.catalogText(context, "zh")
        val en = WidgetCatalog.catalogText(context, "en")
        for (text in listOf(zh, en)) {
            for (type in NodeType.values()) assertTrue("missing ${type.name}", text.contains(type.name))
            for (type in SourceType.values()) assertTrue("missing ${type.name}", text.contains(type.name))
            assertTrue(text.contains("WidgetSpec v3 catalog"))
            assertTrue(text.contains("limits"))
            assertTrue(text.contains("visibleIf"))
            assertTrue(text.contains("deviceFacts"))
            assertTrue(text.contains("temperatureC"))
            assertTrue(text.contains("usedPercent"))
            assertTrue(text.contains("connected"))
            assertTrue(text.contains("steps"))
            assertTrue(text.contains("BATTERY=percent,charging,status"))
        }
        assertTrue("zh and en rules should differ", zh != en)
        assertTrue(zh.contains("root: COLUMN|ROW — 根节点只能是 COLUMN 或 ROW"))
        assertTrue(en.contains("root: COLUMN|ROW — Root must be COLUMN or ROW"))
        val rootZh = zh.lines().first { it.startsWith("root:") }
        val rootEn = en.lines().first { it.startsWith("root:") }
        assertTrue("root lines should differ", rootZh != rootEn)
        val indexZh = WidgetCatalog.templateIndexText(context, "zh")
        val indexEn = WidgetCatalog.templateIndexText(context, "en")
        for (id in expectedIds) {
            assertTrue("index zh missing $id", indexZh.contains(id))
            assertTrue("index en missing $id", indexEn.contains(id))
        }
        assertTrue(indexZh.contains("10"))
        assertTrue(indexEn.contains("10"))
    }

    @Test fun widgetGenerateToolReturnsCatalogTemplateAndValidatesSpec() = runBlocking {
        val tool = WidgetGenerateTool(context)
        val templateResult = tool.execute(buildJsonObject { put("template", JsonPrimitive("steps")) })
        assertFalse(templateResult.startsWith("ERROR:"))
        assertTrue(templateResult.contains("andagent.tool"))
        assertTrue(templateResult.startsWith("TEMPLATE steps"))

        val unknown = tool.execute(buildJsonObject { put("template", JsonPrimitive("nope")) })
        assertTrue(unknown.startsWith("ERROR:"))
        for (id in expectedIds) assertTrue("unknown error missing $id", unknown.contains(id))

        val catalogResult = tool.execute(buildJsonObject { })
        assertTrue(catalogResult.contains("WidgetSpec v3 catalog"))
        assertTrue(catalogResult.contains("clock"))
        for (id in expectedIds) assertTrue("catalog result missing $id", catalogResult.contains(id))
        assertTrue("catalog missing schemaVersion", catalogResult.contains("schemaVersion"))
        assertTrue("catalog missing background", catalogResult.contains("background"))
        assertTrue("catalog missing padding", catalogResult.contains("padding"))
        assertTrue("catalog missing spec line", catalogResult.contains("spec:"))
        assertTrue("catalog missing CHART 60-point contract", catalogResult.contains("60 点") || catalogResult.contains("60 points"))
        assertTrue("catalog missing SCRIPT ctx contract", catalogResult.contains("ctx"))
        assertTrue("catalog missing andagent.tool contract", catalogResult.contains("andagent.tool"))
        assertTrue("catalog missing node note separator", catalogResult.contains(" — "))

        val validSpecJson = WidgetCatalog.find(context, "clock")!!.specJson
        val valid = tool.execute(buildJsonObject {
            put("spec_json", JsonPrimitive(validSpecJson))
            put("validate_only", JsonPrimitive("true"))
        })
        assertTrue(valid.startsWith("VALID"))
        assertNotNull(WidgetCatalog.find(context, "CLOCK"))
        assertNotNull(WidgetCatalog.templates(context).firstOrNull { it.id == "weather" })
    }

    @Test fun widgetGenerateToolRejectsConflictingAndIncompleteArguments() = runBlocking {
        val tool = WidgetGenerateTool(context)
        val both = tool.execute(buildJsonObject {
            put("spec_json", JsonPrimitive("{}"))
            put("template", JsonPrimitive("clock"))
        })
        assertTrue(both.startsWith("ERROR:"))

        val validateWithoutSpec = tool.execute(buildJsonObject {
            put("validate_only", JsonPrimitive("true"))
        })
        assertTrue(validateWithoutSpec.startsWith("ERROR:"))

        val validateWithTemplate = tool.execute(buildJsonObject {
            put("validate_only", JsonPrimitive("true"))
            put("template", JsonPrimitive("clock"))
        })
        assertTrue(validateWithTemplate.startsWith("ERROR:"))
    }
}
