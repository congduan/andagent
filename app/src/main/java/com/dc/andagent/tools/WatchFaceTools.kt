package com.dc.andagent.tools

import android.content.Context
import com.dc.andagent.watchface.EngineWf
import com.dc.andagent.watchface.WatchFaceBuilder
import com.dc.andagent.watchface.WatchFacePusher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

private fun watchFaceDir(context: Context): File = File(context.filesDir, "watchface").apply { mkdirs() }

private fun resolveWatchFaceFile(context: Context, raw: String): File {
    val f = File(raw)
    return if (f.isAbsolute) f else File(watchFaceDir(context), raw)
}

private fun metaFileFor(bin: File): File = File(bin.parentFile, bin.name + ".meta.json")

private fun readMetaPackage(bin: File): String? {
    return try {
        val m = metaFileFor(bin)
        if (!m.isFile) return null
        org.json.JSONObject(m.readText()).optString("packageName").ifEmpty { null }
    } catch (_: Throwable) {
        null
    }
}

private fun safeOutName(raw: String): String? {
    val name = raw.trim()
    if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) return null
    return if (name.endsWith(".bin")) name else "$name.bin"
}

private fun slugify(s: String): String {
    val cleaned = s.trim().lowercase().replace(Regex("[^a-z0-9\\u4e00-\\u9fff]+"), "-").trim('-')
    return if (cleaned.isEmpty()) "face" else cleaned.take(40)
}

/** Inspect / validate an OPPO Watch S enginewf watch-face .bin; extracts preview PNG. */
class WatchFaceInspectTool(private val context: Context) : Tool {
    override val name = "watchface_inspect"
    override val description = "检查/校验 OPPO Watch S 表盘包（enginewf .bin）：解析块结构、CRC、UUID、派生包名与显示名，并导出预览图。路径可绝对或相对于 App 表盘目录。"
    override val parameters = schemaOf(
        "path" to strParam(".bin 文件路径（绝对路径，或表盘目录内的文件名）"),
        required = listOf("path"),
    )

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        val raw = args.strArg("path") ?: return@withContext "ERROR: 缺少 path"
        val f = resolveWatchFaceFile(context, raw)
        if (!f.isFile) return@withContext "ERROR: 找不到文件 ${f.absolutePath}"
        val bytes = f.readBytes()
        val hintPkg = readMetaPackage(f)
        val info = EngineWf.validate(bytes, hintPkg?.let { "$it.bin" } ?: f.name)
        val sb = StringBuilder()
        sb.appendLine("文件：${f.absolutePath}（${info.fileSize} 字节，${info.blocks} 段）")
        sb.appendLine("校验：${if (info.ok) "通过" else "未通过"} · CRC=${info.crcValid} · 可执行脚本=${info.hasScript}")
        if (info.name.isNotEmpty()) sb.appendLine("显示名：${info.name}")
        if (info.uniqueId.isNotEmpty()) {
            sb.appendLine("UUID：${info.uniqueId}")
            sb.appendLine("表盘包名：${info.packageName}")
            sb.appendLine("推送文件名：${info.wireFileName}")
        }
        if (info.issues.isNotEmpty()) sb.appendLine("问题：${info.issues.joinToString("；")}")
        try {
            val png = EngineWf.previewPng(bytes)
            if (png != null) {
                val out = File(context.cacheDir, "wf-preview-${info.uniqueId.take(8).ifEmpty { "x" }}.png")
                out.writeBytes(png)
                sb.appendLine("预览图：${out.absolutePath}")
            }
        } catch (_: Throwable) {
        }
        sb.toString().trim()
    }
}

/** Build a new JS (enginewf script) watch face procedurally. */
class WatchFaceBuildTool(private val context: Context) : Tool {
    override val name = "watchface_build"
    override val description = "在手机端生成一块 OPPO Watch S 表盘（enginewf 脚本表盘 .bin）：深色圆形表盘，大号时间、星期/月/日、步数、电量，含息屏 AOD 层。参数：name 显示名，accent 主色（如 22D3EE），bg 背景色（如 060A13），out 输出文件名（缺省 <名字>.bin），suffix 可选 10 位十六进制（升级同一块表盘时复用）；默认随机后缀，表盘包名 com.heytap.wearable.enginewf.CUSTOM_<suffix>、UUID=md5(包名)。返回 .bin 绝对路径、包名、UUID 和预览图路径。"
    override val parameters = schemaOf(
        "name" to strParam("表盘显示名（如 Aurora / 星环）"),
        "accent" to strParam("强调色，十六进制 RGB 如 22D3EE（青）/ FF8A3D（橙）"),
        "bg" to strParam("背景色，十六进制 RGB 如 060A13（深蓝黑）"),
        "out" to strParam("输出文件名，缺省 <名字>.bin（仅文件名，不含路径）"),
        "suffix" to strParam("可选：10 位十六进制后缀（如 14D8D2A9F1），升级同一表盘时复用"),
        required = listOf("name"),
    )

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        val name = args.strArg("name")?.trim().orEmpty()
        if (name.isEmpty()) return@withContext "ERROR: 缺少 name"
        val accent = args.strArg("accent") ?: "22D3EE"
        val bg = args.strArg("bg") ?: "060A13"
        val suffix = args.strArg("suffix")
        if (suffix != null && !Regex("^[0-9A-Fa-f]{10}$").matches(suffix)) {
            return@withContext "ERROR: suffix 必须是 10 位十六进制（如 14D8D2A9F1）"
        }
        val built = try {
            WatchFaceBuilder.build(name, accent, bg, suffix)
        } catch (t: Throwable) {
            return@withContext "ERROR: 生成失败：${t.message ?: t.javaClass.simpleName}"
        }
        val outName = args.strArg("out")?.takeIf { it.isNotBlank() } ?: (slugify(name) + ".bin")
        val safeName = safeOutName(outName) ?: return@withContext "ERROR: out 只能是不含路径的文件名（不能包含 / \\ 或 ..）"
        val outFile = File(watchFaceDir(context), safeName)
        outFile.writeBytes(built.bin)
        metaFileFor(outFile).writeText(
            org.json.JSONObject()
                .put("packageName", built.packageName)
                .put("uuid", built.uuid)
                .put("name", built.name)
                .put("wireFileName", built.packageName + ".bin")
                .toString()
        )
        val preview = File(context.cacheDir, "wf-build-${built.uuid.take(8)}.png")
        preview.writeBytes(built.previewPng)
        val aod = File(context.cacheDir, "wf-build-${built.uuid.take(8)}-aod.png")
        aod.writeBytes(built.aodPng)

        val sb = StringBuilder()
        sb.appendLine("已生成表盘：${built.name}")
        sb.appendLine("文件：${outFile.absolutePath}（${built.bin.size} 字节）")
        sb.appendLine("UUID：${built.uuid}")
        sb.appendLine("表盘包名：${built.packageName}")
        sb.appendLine("校验：${if (built.info.ok) "通过" else "未通过 ${built.info.issues.joinToString("; ")}"}")
        sb.appendLine("预览图：${preview.absolutePath}")
        sb.appendLine("息屏预览：${aod.absolutePath}")
        sb.appendLine("下一步：watchface_push(path=上述 .bin, confirm=true) 可推送到手表（执行前需用户确认）。")
        sb.toString().trim()
    }
}

/** Push a watch-face .bin to the watch through OPPO Accessory Framework. */
class WatchFacePushTool(private val context: Context) : Tool {
    override val name = "watchface_push"
    override val description = "把 enginewf 表盘 .bin 推送到 OPPO Watch S（走 OPPO Accessory Framework 蓝牙通道，装进系统表盘列表，可在手表长按表盘切换，支持息屏显示）。需要手机已安装 OPPO 健康、手表在线亮屏。破坏性（会写入手表表盘列表）：必须 confirm=true。"
    override val parameters = schemaOf(
        "path" to strParam(".bin 文件路径（绝对路径，或表盘目录内的文件名）"),
        "confirm" to boolParam("确认推送到手表"),
        required = listOf("path"),
    )
    override val destructive = true

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("path") ?: return "ERROR: 缺少 path"
        val f = resolveWatchFaceFile(context, raw)
        if (!f.isFile) return "ERROR: 找不到表盘文件：${f.absolutePath}"
        val hintPkg = readMetaPackage(f)
        val info = EngineWf.validate(f.readBytes(), hintPkg?.let { "$it.bin" } ?: f.name)
        if (!info.ok) {
            return "ERROR: 这不是可推送的 enginewf 表盘包：${info.issues.joinToString("；").ifEmpty { "结构不符" }}"
        }
        if (args.strArg("confirm") != "true") {
            return "CONFIRM_REQUIRED: 即将把表盘「${info.name.ifEmpty { f.name }}」（${info.fileSize} 字节，包名 ${info.packageName}）推送到 OPPO Watch S 的系统表盘列表。请向用户确认后带 confirm=true 重试。"
        }
        val outcome = withContext(Dispatchers.IO) {
            WatchFacePusher(context.applicationContext).push(f, info.wireFileName)
        }
        val sb = StringBuilder()
        sb.appendLine(if (outcome.ok) "OK: ${outcome.message}" else "ERROR: 推送失败：${outcome.message}")
        sb.appendLine("认证旁路：${outcome.authState}")
        if (outcome.trace.isNotEmpty()) {
            sb.appendLine("过程日志：")
            outcome.trace.takeLast(80).forEach { sb.appendLine("  · $it") }
        }
        if (!outcome.ok) {
            sb.appendLine("提示：保持手表亮屏并靠近手机重试；若提示无法修改 secure setting，可一次性执行 adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS")
        }
        return sb.toString().trim()
    }
}
