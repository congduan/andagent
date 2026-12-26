package com.dc.andagent.widget

import android.content.Context
import com.dc.andagent.bridge.PermissionBroker
import com.dc.andagent.i18n.tr
import com.dc.andagent.tools.Tool
import com.dc.andagent.tools.schemaOf
import com.dc.andagent.tools.strArg
import com.dc.andagent.tools.strParam
import com.dc.andagent.widget.model.SpecCodec
import com.dc.andagent.widget.model.WidgetCatalog
import kotlinx.serialization.json.JsonObject

/**
 * Conversation-side widget tools: the agent reads the structured WidgetSpec v3
 * catalog or a built-in template, saves the spec to the widget library, and
 * optionally requests pinning to the home screen.
 */
class WidgetGenerateTool(private val context: Context) : Tool {
    override val name = "widget_generate"
    override val description =
        "返回 WidgetSpec v3 结构化 catalog（8 种节点类型的 JSON Schema、绑定/数据源规则、限制、deviceFacts 字段表）与 10 个内置模板清单。" +
            "template=<id> 取模板完整 JSON 供微调；spec_json 直接校验/保存；validate_only=true 只校验不保存；最后调用 widget_save_and_pin 保存。"

    override val parameters = schemaOf(
        "spec_json" to strParam("完整 WidgetSpec JSON 字符串；给出则校验/保存"),
        "template" to strParam("内置模板 id：clock/battery/weather/agenda/sysmon/countdown/steps/trend/storage/network"),
        "validate_only" to strParam("true 时只校验不保存，返回解析结果"),
    )

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("spec_json")?.trim().orEmpty()
        val templateId = args.strArg("template")?.trim().orEmpty()
        val validateOnly = args.strArg("validate_only") == "true"
        if (raw.isNotEmpty() && templateId.isNotEmpty()) {
            return tr(
                "ERROR: spec_json 与 template 只能给一个，不能同时传入",
                "ERROR: Provide only one of spec_json or template, not both"
            )
        }
        if (validateOnly && raw.isEmpty()) {
            return tr(
                "ERROR: validate_only=true 需要同时提供 spec_json",
                "ERROR: validate_only=true requires spec_json"
            )
        }
        if (raw.isNotEmpty()) {
            return runCatching {
                val spec = SpecCodec.decode(raw) // throws on invalid
                if (validateOnly) {
                    "VALID: WidgetSpec 合法（name=${spec.name}）。可调用 widget_save_and_pin 保存并请求上桌"
                } else {
                    val id = WidgetApi.save(context, raw)
                    "WRITTEN: 小组件已保存（id=$id，name=${spec.name}）。提示用户：到桌面长按空白 → 选择 AndAgent 小组件添加，或由 widget_save_and_pin 直接发起系统 PIN 确认"
                }
            }.getOrElse { "ERROR: WidgetSpec 校验失败：${it.message ?: it.javaClass.simpleName}。请修正 JSON 后重试（字段名/类型必须严格符合 schema）" }
        }
        if (templateId.isNotEmpty()) {
            val template = WidgetCatalog.find(context, templateId)
                ?: return tr(
                    "ERROR: 未知模板 $templateId。可用模板：" + WidgetCatalog.templates(context).joinToString(", ") { it.id },
                    "ERROR: Unknown template $templateId. Available templates: " + WidgetCatalog.templates(context).joinToString(", ") { it.id }
                )
            return "TEMPLATE ${template.id}（${template.name}）\n${template.specJson}\n" +
                tr(
                    "在上面 JSON 基础上按需修改，然后调用 widget_save_and_pin({spec_json: ...})",
                    "Edit the JSON as needed, then call widget_save_and_pin({spec_json: ...})"
                )
        }
        return WidgetCatalog.catalogText(context) + "\n" + WidgetCatalog.templateIndexText(context) +
            "\n" + tr(
                "据此输出完整 WidgetSpec JSON，可先用 ```widget 围栏预览，再 widget_save_and_pin",
                "Use this catalog to output a complete WidgetSpec JSON; preview it in a ```widget fence, then call widget_save_and_pin"
            )
    }
}

class WidgetSaveAndPinTool(private val context: Context) : Tool {
    override val name = "widget_save_and_pin"
    override val description =
        "保存 WidgetSpec 并请求添加到桌面（弹出系统确认框，用户确认后小组件出现在桌面）。spec_json 必须合法。"

    override val parameters = schemaOf(
        "spec_json" to strParam("完整 WidgetSpec JSON"),
    )

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("spec_json") ?: return "ERROR: 缺少 spec_json"
        return runCatching {
            val id = WidgetApi.save(context, raw)
            WidgetApi.pin(context, id)
        }.getOrElse { "ERROR: ${it.message ?: it.javaClass.simpleName}" }
    }
}
