package com.dc.andagent.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * Read-only analyzer for MIFARE Classic dump images produced by nfc_mf_dump.
 * Does not touch NFC, does not authenticate, does not write any file.
 */
class NfcMifareAnalyzeTool : Tool {
    override val name = "nfc_mf_analyze"
    override val description = "只读分析本地 MIFARE Classic 镜像文件（1024/2048/4096 字节，典型来自 nfc_mf_dump 的 dumpFile），不贴卡、不认证、不写卡：识别 1K/2K/4K 卡型与扇区块布局，按 ATQA/SAK 判别 4 字节 NUID / 7 字节 UID 布局、厂商块只读、按 Table 8 脚注折算 Key B 有效权限，按 NXP MF1S50YYX_V1 数据手册 Table 7/Table 8 解读每扇区访问位（含原码/反码自校验），启发式识别值块、提取可打印 ASCII 文本片段，并诚实给出 Android HCE（HostApduService）无法模拟 MIFARE Classic（Crypto-1 非 ISO-DEP）的结论。仅用于自有卡或获授权的安全测试：MIFARE Classic 的 Crypto-1 已被破解，禁止用于未授权卡片。"
    override val parameters = schemaOf(
        "dump_file" to strParam("镜像文件绝对路径（/sdcard/...，典型为 nfc_mf_dump 返回的 dumpFile，如 /sdcard/Download/andagent/dumps/<uid>.bin）"),
        "sector" to intParam("可选：只分析该扇区（0 起）"),
        "include_data" to boolParam("是否输出每块 hex/ASCII（默认 true）"),
        required = listOf("dump_file"),
    )
    override val destructive: Boolean = false

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        try {
            val path = args.strArg("dump_file") ?: return@withContext "ERROR: 缺少 dump_file 参数"
            AdbToolRules.validateRemotePath(path)?.let { return@withContext "ERROR: $it" }
            val allowed = listOf("/sdcard/", "/storage/emulated/0/", "/mnt/sdcard/")
            if (allowed.none { path.startsWith(it) }) {
                return@withContext "ERROR: dump_file 必须在 /sdcard（含 Download）白名单内，当前：$path"
            }
            val file = File(path)
            if (!file.exists()) return@withContext "ERROR: 镜像文件不存在：$path"
            if (!file.isFile) return@withContext "ERROR: 镜像路径不是普通文件：$path"
            val length = file.length()
            if (length != 1024L && length != 2048L && length != 4096L) {
                return@withContext "ERROR: 镜像大小必须是 1024/2048/4096 字节，当前 $length 字节"
            }
            val readBytes = try {
                java.io.FileInputStream(file).use { input ->
                    val buf = ByteArray(4097)
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n < 0) break
                        total += n
                    }
                    buf.copyOf(total)
                }
            } catch (e: Exception) {
                return@withContext "ERROR: 读取镜像失败：${e.message ?: e.javaClass.simpleName}"
            }
            if (readBytes.size > 4096 || readBytes.size.toLong() != length) {
                return@withContext "ERROR: 镜像大小必须是 1024/2048/4096 字节，当前 ${readBytes.size} 字节"
            }
            val image = readBytes
            val includeData = args.boolArg("include_data") ?: true
            val sector = args.intArg("sector")
            when (val result = MifareCardAnalyzer.analyze(image, includeData, sector)) {
                is MifareAnalyzeResult.Success -> result.json.toString()
                is MifareAnalyzeResult.Failure -> "ERROR: ${result.reason}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}
