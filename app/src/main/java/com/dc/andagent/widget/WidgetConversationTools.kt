package com.dc.andagent.widget

import android.content.Context
import com.dc.andagent.bridge.PermissionBroker
import com.dc.andagent.tools.Tool
import com.dc.andagent.tools.schemaOf
import com.dc.andagent.tools.strArg
import com.dc.andagent.tools.strParam
import com.dc.andagent.widget.model.SpecCodec
import kotlinx.serialization.json.JsonObject

/**
 * Conversation-side widget tools: the agent generates a WidgetSpec JSON
 * (schema documented in the tool description), saves it to the widget
 * library, and optionally requests pinning to the home screen.
 */
class WidgetGenerateTool(private val context: Context) : Tool {
    override val name = "widget_generate"
    override val description =
        "生成一个 Android 桌面小组件配置（WidgetSpec JSON）。schemaVersion=3，字段：name、background=#RRGGBB、padding=0..32、root（不是 layout，根节点为 COLUMN/ROW）、data（可选，sources 为名称到数据源的对象）。节点类型：COLUMN/ROW/TEXT/SPACER/PROGRESS/GAUGE/CHART/IMAGE；绑定 LITERAL/DATE/BATTERY/COUNTDOWN/DATA。GAUGE 用 value(0-100) + binding LITERAL/BATTERY/DATA，color 为弧色，height 24..64（默认 48）。CHART 必须 binding=DATA，字段值为逗号/空白分隔的数字（最多 60 点，取最后 60），height 16..64（默认 32）。IMAGE 支持 binding LITERAL（用 image 字段给 URI）或 DATA（字段值为 URI），URI 仅支持 content:// 或 android.resource://，height 16..120（默认 64），不接受 https/file。TEXT/PROGRESS/GAUGE/CHART/IMAGE 可用 DATA 绑定 source/field。data.sources 类型：STATIC(value 对象)、HTTP(https url)、SYSTEM(system=BATTERY|CLOCK|NETWORK|LOCALE|STORAGE|DEVICE_INFO|BATTERY_DETAIL|STEPS_TODAY)、SCRIPT(script 字符串，定义 refresh(ctx) 返回扁平对象；可用 andagent.tool(name,args) 调设备工具)，支持 dependsOn、ttlSeconds、fallback、sample。最多 40 节点、6 层、8 数据源。用户说「做一个显示电量的小组件」等时使用。节点可选 visibleIf 条件显示（source/field/op/value，op 支持 eq/ne/lt/le/gt/ge/empty/notEmpty，根节点不可用，source 必须先定义在 data.sources；例：电量 <20 才显示 → {\"source\":\"sys\",\"field\":\"percent\",\"op\":\"lt\",\"value\":\"20\"}）。生成后调用 widget_save_and_pin 保存。"

    override val parameters = schemaOf(
        "spec_json" to strParam("完整 WidgetSpec JSON 字符串"),
        "validate_only" to strParam("true 时只校验不保存，返回解析结果"),
    )

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("spec_json") ?: return "ERROR: 缺少 spec_json"
        val validateOnly = args.strArg("validate_only") == "true"
        return runCatching {
            val spec = SpecCodec.decode(raw) // throws on invalid
            if (validateOnly == true) {
                "VALID: WidgetSpec 合法（name=${spec.name}）。可调用 widget_save_and_pin 保存并请求上桌"
            } else {
                val id = WidgetApi.save(context, raw)
                "WRITTEN: 小组件已保存（id=$id，name=${spec.name}）。提示用户：到桌面长按空白 → 选择 AndAgent 小组件添加，或由 widget_save_and_pin 直接发起系统 PIN 确认"
            }
        }.getOrElse { "ERROR: WidgetSpec 校验失败：${it.message ?: it.javaClass.simpleName}。请修正 JSON 后重试（字段名/类型必须严格符合 schema）" }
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
