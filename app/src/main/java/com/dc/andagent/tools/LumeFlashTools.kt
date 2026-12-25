package com.dc.andagent.tools

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.provider.OpenableColumns
import com.dc.andagent.usb.EspChip
import com.dc.andagent.usb.EspFlashException
import com.dc.andagent.usb.EspFlasher
import com.dc.andagent.usb.EspImageInput
import com.dc.andagent.usb.EspResetMode
import com.dc.andagent.usb.EspSerialIo
import com.dc.andagent.usb.EspStub
import com.dc.andagent.usb.EspStubAssets
import com.dc.andagent.usb.EspTargets
import com.dc.andagent.usb.LumeFirmware
import com.dc.andagent.usb.LumeFirmwareException
import com.dc.andagent.usb.LumeFirmwareSet
import com.dc.andagent.usb.SerialDeviceKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.security.MessageDigest

val LUME_FLASH_TOOLS = listOf("lume_firmware_inspect", "lume_flash")

private const val INITIAL_BAUD = 115200
private const val MAX_INPUT_FILE_BYTES = 8 * 1024 * 1024

private fun strArrayParam(description: String) = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", buildJsonObject { put("type", "string") })
}

private fun JsonObject.strArrayArg(key: String): List<String> {
    val el = this[key] ?: return emptyList()
    if (el !is JsonArray) return emptyList()
    return el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * Lume（ESP32-S3）整包固件检测与烧录：从本地绝对路径或 file_pick 的 content:// URI 读文件，
 * 由纯 JVM 的 LumeFirmware 解析偏移，再由 EspFlasher.flashMany 在一次 USB 会话内烧完所有镜像。
 * 本工具自行打开 USB 设备，不依赖 usb_serial_open。
 */
class LumeFlashTool(private val context: Context, override val name: String) : Tool {
    override val description: String = when (name) {
        "lume_firmware_inspect" ->
            "解析用户选中的 Lume 固件文件集（支持 flash_args、按文件名推断的 4 件套、单个 zip、单个 *-merged.bin 合并镜像、单个 lume.bin 应用镜像），返回镜像清单/偏移/大小/sha256，不碰设备。paths 为本地文件绝对路径数组，uris 为 file_pick 返回的 content:// URI 数组，二者至少提供一个；单个 .zip 按 magic 自动识别。"

        else ->
            "把完整 Lume/ESP32-S3 固件集经 USB OTG 一次烧好（bootloader 0x0 / 分区表 0x8000 / 应用 0x10000 / ota_data 0x910000，或合并镜像直接写 0x0），一个连接内多镜像、不中途复位、逐镜像 MD5 校验、结束硬复位；支持从 paths（本地绝对路径）或 file_pick 的 uris（content:// URI）读取，二者至少一个，单个 .zip 或单个 *-merged.bin 合并镜像亦可。无需先 usb_serial_open（工具自己开设备）；需先 otg_request(permission=usb)。可选 device_id（usb_list 的 deviceId，省略则自动选唯一候选串口设备）、flash_size_mb、baud（省略则不切速）、loader=auto|rom（默认 auto，先 stub、失败降级 ROM）。破坏性：改写芯片 flash。协议对齐 esptool 4.13，但本机无真机回环，真机首次烧录仍待用户实测。"
    }

    override val parameters = schemaOf(
        "paths" to strArrayParam("本地固件文件绝对路径数组（如 /sdcard/Download/bootloader.bin），可与 uris 混用；二者至少一个"),
        "uris" to strArrayParam("file_pick 返回的 content:// URI 数组，可与 paths 混用；二者至少一个"),
        *(if (name == "lume_flash") arrayOf(
            "device_id" to intParam("usb_list 返回的 deviceId；省略则自动选唯一候选串口设备"),
            "flash_size_mb" to intParam("flash 容量 MB，可选；省略则取 flash_args 的 --flash_size 或 bootloader 头编码，都没有按 16MB"),
            "baud" to intParam("可选烧录波特率 115200..2000000；省略则不切速"),
            "loader" to strParam("auto（默认：先 stub，失败降级 ROM）| rom（不尝试 stub）"),
        ) else emptyArray()),
    )

    override val destructive: Boolean = name == "lume_flash"

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        runCatching {
            when (name) {
                "lume_firmware_inspect" -> inspect(args)
                "lume_flash" -> flash(args)
                else -> "ERROR: 未知工具 $name"
            }
        }.getOrElse { e ->
            val stage = when (e) {
                is LumeFirmwareException -> "固件解析"
                is EspFlashException -> "烧录"
                else -> "执行"
            }
            "ERROR: $stage: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun inspect(args: JsonObject): String {
        val fw = readFirmwareSet(args)
        return buildJsonObject {
            put("status", "OK")
            put("source", fw.source)
            put("appOnly", fw.appOnly)
            put("totalBytes", fw.totalBytes)
            fw.flashSizeFromArgs?.let { put("flashSizeBytes", it) }
            put("images", JsonArray(fw.images.map { img ->
                buildJsonObject {
                    put("name", img.name)
                    put("offset", img.offset)
                    put("offsetHex", "0x${img.offset.toString(16)}")
                    put("bytes", img.data.size)
                    put("sha256", sha256Hex(img.data))
                }
            }))
            put("warnings", JsonArray(fw.warnings.map { JsonPrimitive(it) }))
        }.toString()
    }

    private fun flash(args: JsonObject): String {
        val fw = readFirmwareSet(args)
        val deviceId = args.intArg("device_id")
        val flashSizeMb = args.intArg("flash_size_mb")
        require(flashSizeMb == null || flashSizeMb in 1..32) { "flash_size_mb 需 1..32" }
        val flashSizeBytes = flashSizeMb?.let { it * 1024 * 1024 }
        val baud = args.intArg("baud")
        require(baud == null || baud in 115200..2000000) { "baud 需 115200..2000000" }
        val loader = args.strArg("loader") ?: "auto"
        require(loader in setOf("auto", "rom")) { "loader 仅支持 auto | rom" }

        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = selectDevice(usb, deviceId)
        val kind = SerialDeviceKind.detect(device)
            ?: return "ERROR: USB 设备: 不支持的串口芯片 VID=%04x PID=%04x".format(device.vendorId, device.productId)
        if (!usb.hasPermission(device)) {
            return "ERROR: USB 设备: 设备尚未授权；先调用 otg_request(permission=usb) 再重试"
        }
        if (SerialSessions.sessions.values.any { it.deviceId == device.deviceId }) {
            return "ERROR: USB 设备: 设备正在被 usb_serial_open 占用，请先 usb_serial_close"
        }
        val iface = SerialDeviceKind.dataInterface(device, kind)
            ?: return "ERROR: USB 设备: $kind 无可用 bulk IN/OUT 数据接口"
        val connection = usb.openDevice(device)
            ?: return "ERROR: USB 设备: UsbManager.openDevice 失败；确认授权后重试"
        val port = SerialDeviceKind.create(device, kind)
        try {
            port.open(connection, iface)
            port.setBaud(INITIAL_BAUD, 8, 1, "none")
            // CdcAcmPort.open 会置 DTR+RTS asserted（True=拉低，等于按住 BOOT+RESET）；
            // S3 内置 USB-JTAG 会被按在复位里，必须在 SYNC 前放开并等待 100ms。
            port.setDtrRts(false, false)
            Thread.sleep(100)

            val io = object : EspSerialIo {
                override fun read(buf: ByteArray, timeoutMs: Int): Int = port.read(buf, timeoutMs)
                override fun write(buf: ByteArray): Int = port.write(buf)
            }
            val control: (Boolean, Boolean) -> Unit = { d, r -> port.setDtrRts(d, r) }
            val setBaud: ((Int) -> Unit)? = if (baud != null) { { b -> port.setBaud(b, 8, 1, "none") } } else null
            val stubProvider: ((EspChip) -> EspStub?)? = if (loader == "rom") null else ::loadStub
            val r = EspFlasher(
                io, control, { ms -> Thread.sleep(ms) }, setBaud, INITIAL_BAUD,
                stubProvider, vidPid = device.vendorId to device.productId,
            ).flashMany(
                fw.images.map { EspImageInput(it.name, it.offset, it.data) },
                flashSizeBytes, baud, EspResetMode.AUTO,
            )
            return buildJsonObject {
                put("status", "OK")
                put("chip", r.chip)
                if (r.chipId != null) put("chipId", r.chipId) else put("chipId", kotlinx.serialization.json.JsonNull)
                put("loader", r.loader)
                put("resetMode", r.resetMode)
                put("flashSizeBytes", r.flashSizeBytes)
                put("totalBytes", r.totalBytes)
                put("elapsedMs", r.elapsedMs)
                put("images", JsonArray(r.images.map { img ->
                    buildJsonObject {
                        put("name", img.name)
                        put("offset", img.offset)
                        put("offsetHex", "0x${img.offset.toString(16)}")
                        put("bytes", img.bytes)
                        put("blocks", img.blocks)
                        put("md5", img.md5)
                        put("verified", img.verified)
                        put("elapsedMs", img.elapsedMs)
                    }
                }))
                put("warnings", JsonArray(r.warnings.map { JsonPrimitive(it) }))
            }.toString()
        } finally {
            runCatching { port.close() }
            runCatching { connection.close() }
        }
    }

    private fun selectDevice(usb: UsbManager, deviceId: Int?): UsbDevice {
        val devices = usb.deviceList.values.toList()
        if (deviceId != null) {
            val matched = devices.filter { it.deviceId == deviceId }
            if (matched.isEmpty()) {
                throw IllegalArgumentException("USB 设备: 未找到 deviceId=$deviceId；先调用 usb_list 查看")
            }
            return matched.single()
        }
        val candidates = devices.filter { SerialDeviceKind.detect(it) != null }
        if (candidates.isEmpty()) {
            throw IllegalArgumentException("USB 设备: 未找到 USB 串口设备，请连接板子后重试（先 usb_list 查看）")
        }
        if (candidates.size > 1) {
            val list = candidates.joinToString("；") { "#${it.deviceId} VID=%04x PID=%04x".format(it.vendorId, it.productId) }
            throw IllegalArgumentException("USB 设备: 找到多个候选串口设备，请用 device_id 指定：$list")
        }
        return candidates.single()
    }

    /** 从 assets/esp_stub/<stubKey>.bin 读取并校验该芯片的 stub；任何异常返回 null → 触发 ROM 降级。 */
    private fun loadStub(chip: EspChip): EspStub? {
        val key = EspTargets.stubKeyFor(chip) ?: return null
        return try {
            val blob = context.assets.open("${EspStubAssets.ASSET_DIR}/$key.bin").use { it.readBytes() }
            EspStubAssets.load(chip, blob)
        } catch (e: Exception) {
            null
        }
    }

    private fun readFirmwareSet(args: JsonObject): LumeFirmwareSet {
        val paths = args.strArrayArg("paths")
        val uris = args.strArrayArg("uris")
        require(paths.isNotEmpty() || uris.isNotEmpty()) { "缺少 paths 与 uris（至少提供一个）" }
        val entries = ArrayList<Pair<String, ByteArray>>()
        for (p in paths) {
            val f = File(p)
            require(f.isFile) { "固件文件不存在或非普通文件：$p" }
            require(f.length() <= MAX_INPUT_FILE_BYTES) { "固件文件超过 8MB 上限：$p（${f.length()} 字节）" }
            entries += f.name to f.readBytes()
        }
        for (u in uris) {
            val uri = runCatching { Uri.parse(u) }.getOrNull()
                ?: throw LumeFirmwareException("无效 URI：$u")
            val name = displayName(uri)
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_INPUT_FILE_BYTES) {
                        throw LumeFirmwareException("固件文件超过 8MB 上限：$name")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: throw LumeFirmwareException("无法读取 content:// URI：$u")
            entries += name to bytes
        }
        val zips = entries.filter { LumeFirmware.isZip(it.second) }
        return when {
            zips.size == 1 && entries.size == 1 -> LumeFirmware.parseZip(zips.single().second)
            zips.isNotEmpty() -> throw LumeFirmwareException("多个文件同时包含 ZIP，请只选一个 ZIP 或选择展开后的扁平固件文件")
            else -> LumeFirmware.parse(entries)
        }
    }

    private fun displayName(uri: Uri): String {
        val column = OpenableColumns.DISPLAY_NAME
        val queried = try {
            context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(c.getColumnIndex(column)) else null
            }
        } catch (e: Exception) { null }
        val raw = queried ?: uri.lastPathSegment ?: throw LumeFirmwareException("无法从 URI 推断文件名：$uri")
        val decoded = try { URLDecoder.decode(raw, "UTF-8") } catch (e: Exception) { raw }
        return decoded.replace('\\', '/').substringAfterLast('/').substringAfterLast(':')
    }
}
