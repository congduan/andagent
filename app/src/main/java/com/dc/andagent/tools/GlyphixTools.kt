package com.dc.andagent.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.dc.andagent.glyphix.GlyphixMasClient
import com.dc.andagent.glyphix.GlyphixToolchain
import kotlinx.serialization.json.JsonObject
import java.io.File

private fun resolveGlyphixProjectDir(context: Context, raw: String): File {
    val f = File(raw)
    return if (f.isAbsolute) f else File(File(context.filesDir, "glyphix/projects"), raw)
}

private val PACKAGE_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

class GlyphixStatusTool(
    private val client: GlyphixMasClient,
    private val toolchain: GlyphixToolchain,
) : Tool {
    override val name = "glyphix_status"
    override val description = "OPPO Watch S（Glyphix OS）侧载通道状态：连接 OPPO 健康 的 Glyphix MAS 服务、MAS 版本、手表连接/认证状态、设备信息、工具链安装状态。"
    override val parameters = schemaOf()

    override suspend fun execute(args: JsonObject): String {
        val info = client.ensureConnected()
        val sb = StringBuilder()
        sb.appendLine("状态：${info.state} · ${info.message}")
        if (info.masVersion > 0) sb.appendLine("Glyphix MAS 版本：${info.masVersion}")
        sb.appendLine("手表已连接：${if (info.deviceConnected) "是" else "否"}")
        val auth = if (info.authenticated || client.awaitAuthBrief()) true else false
        sb.appendLine("已通过认证：${if (auth) "是" else "否（认证回执只用于事件通道，不影响安装/卸载/启动）"}")
        sb.appendLine("心跳：${client.heartbeatCount()} 次 · RPC 日志缓存 ${client.rpcLogs().size} 条")
        if (info.state == GlyphixMasClient.State.READY) {
            val dev = client.deviceInfo()
            sb.appendLine("设备信息：${dev.take(800)}")
        }
        sb.appendLine(toolchain.status())
        return sb.toString().trim()
    }
}

class GlyphixToolchainTool(private val toolchain: GlyphixToolchain) : Tool {
    override val name = "glyphix_toolchain"
    override val description = "Glyphix 构建工具链（手机端 gx 构建器）管理：action=status 查看是否已安装；action=setup 下载并安装（约 22MB，一次性；arm64 设备通过 proot+qemu 运行官方 gx）。"
    override val parameters = schemaOf(
        "action" to strParam("status（默认）| setup"),
    )
    override val destructive = false

    override suspend fun execute(args: JsonObject): String {
        return when ((args.strArg("action") ?: "status").lowercase()) {
            "setup" -> toolchain.ensureInstalled()
            "status" -> toolchain.status()
            else -> "ERROR: 未知 action，支持 status|setup"
        }
    }
}

class GlyphixNewTool(private val context: Context) : Tool {
    override val name = "glyphix_new"
    override val description = "创建 Glyphix 手表应用工程骨架（manifest.json + app.js + main/index.ux + 192x192 图标）。project_dir 可给绝对路径或短名（落在 app 私有目录 glyphix/projects/<短名>）；package 形如 com.example.foo（全局唯一）；name ≤6 个汉字。"
    override val parameters = schemaOf(
        "project_dir" to strParam("工程目录（绝对路径或短名）"),
        "package" to strParam("应用包名，如 com.example.demo"),
        "name" to strParam("应用显示名（≤6 汉字）"),
        required = listOf("project_dir", "package"),
    )

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("project_dir") ?: return "ERROR: 缺少 project_dir"
        val pkg = args.strArg("package") ?: return "ERROR: 缺少 package"
        if (!PACKAGE_RE.matches(pkg)) return "ERROR: 包名不合规（需形如 com.example.foo，仅字母数字下划线和点）"
        val appName = args.strArg("name") ?: pkg.substringAfterLast('.')
        val dir = resolveGlyphixProjectDir(context, raw)
        val src = File(dir, "src")
        if (File(src, "manifest.json").exists() && args.strArg("overwrite") != "true") {
            return "ERROR: ${dir.absolutePath} 已有工程（src/manifest.json 存在）；换目录或加 overwrite=true"
        }
        File(src, "main").mkdirs()
        File(src, "assets").mkdirs()
        File(src, "manifest.json").writeText(
            """
            {
              "package": "$pkg",
              "name": "$appName",
              "icon": "/assets/icon.png",
              "versionName": "1.0.0",
              "versionCode": 1,
              "router": { "entry": "main", "pages": { "main": { "component": "index" } } },
              "config": { "designWidth": 466 }
            }
            """.trimIndent() + "\n"
        )
        File(src, "app.js").writeText(
            """
            export default {
              onCreate() {
                console.log('app onCreate')
              },
              onShow() {},
              onHide() {},
              onDestroy() {}
            }
            """.trimIndent() + "\n"
        )
        File(src, "main/index.ux").writeText(
            """
            <template>
              <div class="page">
                <p class="title">$appName</p>
                <p class="tip">Hello Glyphix</p>
              </div>
            </template>

            <style>
              .page {
                width: 466px;
                height: 466px;
                display: flex;
                flex-direction: column;
                justify-content: center;
                align-items: center;
                background-color: #0b0d11;
              }
              .title {
                font-size: 42px;
                color: #ffffff;
                text-align: center;
              }
              .tip {
                margin-top: 12px;
                font-size: 24px;
                color: #9aa4b2;
                text-align: center;
              }
            </style>

            <script>
            export default {
              data: {}
            }
            </script>
            """.trimIndent() + "\n"
        )
        val icon = File(src, "assets/icon.png")
        runCatching { writeDefaultIcon(icon) }.onFailure {
            return "ERROR: 生成图标失败：${it.message}"
        }
        return "OK: 已创建工程 ${dir.absolutePath}\n" +
            "manifest: ${File(src, "manifest.json").absolutePath}\n" +
            "页面: ${File(src, "main/index.ux").absolutePath}\n" +
            "下一步：编辑 src 后调用 glyphix_build(project_dir=\"${dir.absolutePath}\")"
    }

    private fun writeDefaultIcon(file: File) {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#0F172A"))
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#10B981") }
        c.drawRoundRect(16f, 16f, size - 16f, size - 16f, 40f, 40f, bg)
        val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 108f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val baseline = size / 2f - (fg.descent() + fg.ascent()) / 2f
        c.drawText("G", size / 2f, baseline, fg)
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }
}

class GlyphixBuildTool(
    private val context: Context,
    private val toolchain: GlyphixToolchain,
) : Tool {
    override val name = "glyphix_build"
    override val description = "用手机端 gx 构建 Glyphix 手表应用（proot+qemu 运行官方工具链，目标设备 oppo-rtos-watch 466x466）：project_dir 为工程根目录（含 src/manifest.json）。成功返回 bundle.pkg 绝对路径，可直接喂给 glyphix_install。首次使用前需 glyphix_toolchain(action=setup)。"
    override val parameters = schemaOf(
        "project_dir" to strParam("工程目录（绝对路径或短名）"),
        "timeout_s" to intParam("构建超时秒数，默认 180"),
        required = listOf("project_dir"),
    )

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("project_dir") ?: return "ERROR: 缺少 project_dir"
        val dir = resolveGlyphixProjectDir(context, raw)
        if (!dir.isDirectory) return "ERROR: 工程目录不存在：${dir.absolutePath}"
        val timeout = (args.intArg("timeout_s") ?: 180).coerceIn(30, 600)
        val outcome = toolchain.build(dir, timeout)
        return if (outcome.ok) {
            "OK: 构建成功\npkg: ${outcome.pkgPath}\n" + outcome.output.takeLast(1200)
        } else {
            outcome.output
        }
    }
}

class GlyphixInstallTool(
    private val client: GlyphixMasClient,
    private val toolchain: GlyphixToolchain,
    private val context: Context,
) : Tool {
    override val name = "glyphix_install"
    override val description = "把手表应用包安装到 OPPO Watch S（走 OPPO 健康 的 Glyphix MAS 调试通道，无需 PC）。path 可以是 .pkg 文件路径，也可以是 Glyphix 工程目录（目录会先 glyphix_build 再安装）。破坏性：必须 confirm=true。"
    override val parameters = schemaOf(
        "path" to strParam(".pkg 文件绝对路径，或工程目录"),
        "confirm" to boolParam("确认安装到手表"),
        "timeout_s" to intParam("安装等待秒数，默认 60"),
        required = listOf("path"),
    )
    override val destructive = true

    override suspend fun execute(args: JsonObject): String {
        val raw = args.strArg("path") ?: return "ERROR: 缺少 path"
        val target = resolveGlyphixProjectDir(context, raw)
        val isProjectDir = target.isDirectory && File(target, "src/manifest.json").isFile
        if (!isProjectDir && !target.isFile) return "ERROR: 找不到 .pkg 文件：${target.absolutePath}"
        if (args.strArg("confirm") != "true") {
            val what = if (isProjectDir) "构建工程 ${target.name} 并安装到 OPPO Watch S 手表" else "把 ${target.name}（${target.length()} 字节）安装到 OPPO Watch S 手表"
            return "CONFIRM_REQUIRED: 即将$what。请向用户确认后带 confirm=true 重试。"
        }
        var pkg: File = target
        var builtNote = ""
        if (isProjectDir) {
            val outcome = toolchain.build(target, 180)
            if (!outcome.ok || outcome.pkgPath == null) return outcome.output
            pkg = File(outcome.pkgPath!!)
            builtNote = "（已先构建：${pkg.name}）\n"
        }
        if (!pkg.isFile) return "ERROR: 找不到 .pkg 文件：${pkg.absolutePath}"
        val head = runCatching { pkg.inputStream().use { val b = ByteArray(2); it.read(b); b } }.getOrNull()
        if (!com.dc.andagent.glyphix.GlyphixArchive.isPkgMagic(head)) {
            return "ERROR: ${pkg.name} 不是合法 Glyphix 包（魔数不是 CR）"
        }
        val info = client.ensureConnected()
        if (info.state != GlyphixMasClient.State.READY) return "ERROR: 侧载通道未就绪：${info.message}"
        val timeoutMs = (args.intArg("timeout_s") ?: 60).coerceIn(10, 180) * 1000L
        val res = client.install(pkg, timeoutMs)
        return builtNote + res
    }
}

class GlyphixLaunchTool(private val client: GlyphixMasClient) : Tool {
    override val name = "glyphix_launch"
    override val description = "在 OPPO Watch S 上启动已安装的 Glyphix 应用（表端 LPC app_launch_svc）。"
    override val parameters = schemaOf(
        "package" to strParam("应用包名，如 com.example.demo"),
        required = listOf("package"),
    )

    override suspend fun execute(args: JsonObject): String {
        val pkg = args.strArg("package") ?: return "ERROR: 缺少 package"
        val info = client.ensureConnected()
        if (info.state != GlyphixMasClient.State.READY) return "ERROR: 侧载通道未就绪：${info.message}"
        return client.launch(pkg)
    }
}

class GlyphixUninstallTool(private val client: GlyphixMasClient) : Tool {
    override val name = "glyphix_uninstall"
    override val description = "卸载 OPPO Watch S 上的 Glyphix 应用（表端 LPC app_uninstall_svc）。破坏性：必须 confirm=true。"
    override val parameters = schemaOf(
        "package" to strParam("应用包名"),
        "confirm" to boolParam("确认卸载"),
        required = listOf("package"),
    )
    override val destructive = true

    override suspend fun execute(args: JsonObject): String {
        val pkg = args.strArg("package") ?: return "ERROR: 缺少 package"
        if (args.strArg("confirm") != "true") {
            return "CONFIRM_REQUIRED: 即将从手表卸载应用 $pkg（会结束该应用并删除其数据）。请向用户确认后带 confirm=true 重试。"
        }
        val info = client.ensureConnected()
        if (info.state != GlyphixMasClient.State.READY) return "ERROR: 侧载通道未就绪：${info.message}"
        return client.uninstall(pkg)
    }
}

class GlyphixListTool(private val client: GlyphixMasClient) : Tool {
    override val name = "glyphix_list"
    override val description = "列出 OPPO Watch S 上已安装的 Glyphix 应用（表端 LPC app_list_svc）。"
    override val parameters = schemaOf()

    override suspend fun execute(args: JsonObject): String {
        val info = client.ensureConnected()
        if (info.state != GlyphixMasClient.State.READY) return "ERROR: 侧载通道未就绪：${info.message}"
        return client.listApps()
    }
}

class GlyphixLogTool(private val client: GlyphixMasClient) : Tool {
    override val name = "glyphix_log"
    override val description = "OPPO Watch S 表端 RPC 日志流：action=on 开启（表端开始推日志）、off 关闭、read 读取缓存（最多 200 条）、clear 清空。排障第一入口（app.life/lvgl/mas.ffi 等日志）。"
    override val parameters = schemaOf(
        "action" to strParam("on | off | read（默认）| clear"),
        "limit" to intParam("read 返回条数，默认 80"),
    )

    override suspend fun execute(args: JsonObject): String {
        when ((args.strArg("action") ?: "read").lowercase()) {
            "on", "off" -> {
                val info = client.ensureConnected()
                if (info.state != GlyphixMasClient.State.READY) return "ERROR: 侧载通道未就绪：${info.message}"
                return client.setRpcLog((args.strArg("action") ?: "read").lowercase() == "on")
            }
            "clear" -> { client.clearRpcLogs(); return "OK: 已清空日志缓存" }
            "read" -> {
                val limit = (args.intArg("limit") ?: 80).coerceIn(1, 200)
                val logs = client.rpcLogs()
                if (logs.isEmpty()) return "暂无日志（先 glyphix_log(action=on)，再在手表上操作应用）"
                return logs.takeLast(limit).joinToString("\n")
            }
            else -> return "ERROR: 未知 action，支持 on|off|read|clear"
        }
    }
}
