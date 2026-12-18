package com.dc.andagent.glyphix

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 手机端 Glyphix 构建链：按需下载 x86_64 工具链载荷（gx + glibc rootfs + proot + qemu-user-x86_64），
 * 用 `proot -q qemu-x86_64 -0 -r rootfs /opt/glyphix/bin/gx build -d oppo-rtos-watch -f` 直接出 bundle.pkg。
 *
 * 载荷布局（release asset glyphix-toolchain-aarch64.tar.gz）：
 *   glyphix-toolchain/termux/bin/{proot,qemu-x86_64}
 *   glyphix-toolchain/termux/lib/ libs (bionic 依赖)
 *   glyphix-toolchain/rootfs/...               (glibc x86_64 + opt/glyphix/{bin/gx,share/...})
 */
class GlyphixToolchain(private val context: Context) {

    private val baseDir = File(context.filesDir, "glyphix-toolchain")
    private val rootDir = File(baseDir, "glyphix-toolchain")
    private val tmpDir = File(context.filesDir, "glyphix-tmp")

    fun toolchainRoot(): File = rootDir
    fun gxPath(): File = File(rootDir, "rootfs/opt/glyphix/bin/gx")

    fun isInstalled(): Boolean =
        gxPath().isFile &&
            File(rootDir, "termux/bin/proot").isFile &&
            File(rootDir, "termux/bin/qemu-x86_64").isFile &&
            File(rootDir, "rootfs/lib64/ld-linux-x86-64.so.2").isFile

    fun status(): String {
        val installed = isInstalled()
        val sizeMb = if (baseDir.exists()) baseDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } / 1024 / 1024 else 0
        return buildString {
            append("工具链：${if (installed) "已安装" else "未安装"}")
            if (installed) append("（占用 ${sizeMb}MB，${baseDir.absolutePath}）")
            append("\n设备 ABI：${android.os.Build.SUPPORTED_ABIS.joinToString("/")}")
            if (!installed) append("\n调用 glyphix_toolchain(action=setup) 下载并安装（约 22MB，一次即可）")
            if (!installed) append("\n主下载源：$PRIMARY_URL")
        }
    }

    /** 下载 + 校验 + 解包。返回人类可读结果（失败为 ERROR: 开头）。 */
    suspend fun ensureInstalled(): String = withContext(Dispatchers.IO) {
        if (isInstalled()) return@withContext "工具链已就绪：${rootDir.absolutePath}"
        val abis = android.os.Build.SUPPORTED_ABIS
        if (abis.none { it == "arm64-v8a" }) {
            return@withContext "ERROR: 工具链载荷是 aarch64 版本（proot/qemu 为 Android arm64），当前设备 ABI=${abis.joinToString("/")} 不支持"
        }
        tmpDir.mkdirs()
        val archive = File(tmpDir, "glyphix-toolchain-aarch64.tar.gz")
        var lastErr = ""
        for (url in TOOLCHAIN_URLS) {
            val dl = runCatching { download(url, archive) }.getOrElse { e ->
                lastErr = "${url} -> ${e.message ?: e.javaClass.simpleName}"
                null
            }
            if (dl == null) continue
            val sha = sha256(archive)
            if (!sha.equals(EXPECTED_SHA256, ignoreCase = true)) {
                lastErr = "${url} 校验失败：sha256=$sha"
                archive.delete()
                continue
            }
            val staging = File(tmpDir, "extract-${System.currentTimeMillis()}")
            val report = runCatching {
                archive.inputStream().use { GlyphixArchive.extractTarGz(it, staging) }
            }.getOrElse { e ->
                lastErr = "解包失败：${e.message ?: e.javaClass.simpleName}"
                staging.deleteRecursively()
                null
            }
            if (report != null) {
                // staging/glyphix-toolchain -> baseDir/glyphix-toolchain
                baseDir.deleteRecursively()
                baseDir.mkdirs()
                val srcRoot = File(staging, "glyphix-toolchain")
                if (!srcRoot.isDirectory) {
                    lastErr = "载荷结构异常：缺少 glyphix-toolchain/ 顶层目录"
                    staging.deleteRecursively()
                    continue
                }
                if (!srcRoot.renameTo(rootDir)) {
                    srcRoot.copyRecursively(rootDir, overwrite = true)
                    srcRoot.deleteRecursively()
                }
                staging.deleteRecursively()
                archive.delete()
                // 可执行权限在解包时按 tar mode 恢复；保险起见兜底置位
                listOf(
                    File(rootDir, "termux/bin/proot"),
                    File(rootDir, "termux/bin/qemu-x86_64"),
                    gxPath(),
                    File(rootDir, "rootfs/opt/glyphix/bin/glyphix-jsc"),
                    File(rootDir, "rootfs/opt/glyphix/bin/image-forge"),
                    File(rootDir, "rootfs/opt/glyphix/bin/groc"),
                    File(rootDir, "rootfs/opt/glyphix/bin/font-forge"),
                ).forEach { runCatching { it.setExecutable(true, false) } }
                if (isInstalled()) {
                    return@withContext "工具链安装完成：${report.files} 个文件 → ${rootDir.absolutePath}"
                }
                lastErr = "解包完成但关键文件缺失"
            }
        }
        "ERROR: 工具链下载/安装失败（${lastErr.ifEmpty { "所有镜像均不可用" }}）"
    }

    private fun download(url: String, out: File): Long {
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val req = Request.Builder().url(url).header("User-Agent", "AndAgent").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("空响应")
            out.outputStream().use { os ->
                body.byteStream().copyTo(os, 64 * 1024)
            }
            return out.length()
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    data class BuildOutcome(val ok: Boolean, val output: String, val pkgPath: String?)

    /** 执行 gx build。projectDir 必须是含 src/manifest.json 的工程根目录。 */
    suspend fun build(projectDir: File, timeoutSec: Int = 180): BuildOutcome = withContext(Dispatchers.IO) {
        if (!isInstalled()) {
            return@withContext BuildOutcome(false, "ERROR: 工具链未安装，请先调用 glyphix_toolchain(action=setup)", null)
        }
        val manifest = File(projectDir, "src/manifest.json")
        if (!manifest.isFile) {
            return@withContext BuildOutcome(false, "ERROR: 不是 Glyphix 工程（缺少 ${manifest.absolutePath}）", null)
        }
        tmpDir.mkdirs()
        val cmd = buildCommand(projectDir)
        val pb = ProcessBuilder(cmd)
        pb.directory(projectDir)
        pb.redirectErrorStream(true)
        val env = pb.environment()
        // proot / qemu 是 Termux 构建的 bionic 可执行文件：RUNPATH 写死 /data/data/com.termux/files/usr/lib，
        // 必须用 LD_LIBRARY_PATH 指到载荷里的 termux/lib。
        env["LD_LIBRARY_PATH"] = File(rootDir, "termux/lib").absolutePath
        env["PROOT_TMP_DIR"] = tmpDir.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
        env["HOME"] = "/root"
        env["TMPDIR"] = "/tmp"
        env.remove("LD_PRELOAD")
        val output = StringBuilder()
        val proc = runCatching { pb.start() }.getOrElse { e ->
            return@withContext BuildOutcome(false, "ERROR: 启动 proot 失败：${e.message ?: e.javaClass.simpleName}", null)
        }
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { br ->
                    val buf = CharArray(2048)
                    while (true) {
                        val n = br.read(buf)
                        if (n < 0) break
                        output.append(buf, 0, n)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = runCatching { proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS) }.getOrDefault(false)
        if (!finished) {
            proc.destroyForcibly()
            reader.join(1000)
            val tail = output.toString().takeLast(1500)
            return@withContext BuildOutcome(false, "ERROR: 构建超时 ${timeoutSec}s\n$tail", null)
        }
        reader.join(1500)
        val exit = proc.exitValue()
        val text = output.toString()
        val pkg = findBuiltPkg(projectDir)
        if (exit == 0 && pkg != null) {
            BuildOutcome(true, text, pkg.absolutePath)
        } else {
            BuildOutcome(false, "ERROR: gx build 退出码 $exit\n${text.takeLast(3000)}", pkg?.absolutePath)
        }
    }

    /** 纯函数：拼 proot 命令行（方便单测/诊断）。 */
    fun buildCommand(projectDir: File): List<String> {
        val proot = File(rootDir, "termux/bin/proot")
        val qemu = File(rootDir, "termux/bin/qemu-x86_64")
        val rootfs = File(rootDir, "rootfs")
        return listOf(
            proot.absolutePath,
            "-q", qemu.absolutePath,
            "-0",
            "-r", rootfs.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${projectDir.absolutePath}:/work",
            "-w", "/work",
            "/opt/glyphix/bin/gx", "build",
            "-d", "oppo-rtos-watch", "-f",
        )
    }

    fun findBuiltPkg(projectDir: File): File? {
        val dist = File(projectDir, ".glyphix-work/dist/oppo-rtos-watch")
        val dirs = dist.listFiles() ?: return null
        return dirs.map { File(it, "bundle.pkg") }.firstOrNull { it.isFile }
    }

    companion object {
        const val EXPECTED_SHA256 = "d5e22720a688a6ba8bf64b3aa0af947d0b0cc52198360cc89107398d6b7ff033"
        const val PRIMARY_URL = "https://www.congduan.online/dl/glyphix-toolchain-aarch64.tar.gz"
        val TOOLCHAIN_URLS = listOf(
            PRIMARY_URL,
            "https://gh-proxy.com/https://github.com/congduan/andagent/releases/download/glyphix-toolchain-v1/glyphix-toolchain-aarch64.tar.gz",
            "https://github.com/congduan/andagent/releases/download/glyphix-toolchain-v1/glyphix-toolchain-aarch64.tar.gz",
        )
    }
}
