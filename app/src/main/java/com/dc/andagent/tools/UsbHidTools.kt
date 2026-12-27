package com.dc.andagent.tools

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.dc.andagent.usb.HidControl
import com.dc.andagent.usb.HidDescriptor
import com.dc.andagent.usb.HidKeyboard
import com.dc.andagent.usb.HidKeyboardStream
import com.dc.andagent.usb.HidReportDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import kotlin.math.min

/**
 * R158：USB HID 键盘/小键盘输入读取（usb_hid_list / usb_hid_read）。
 *
 * usb_hid_list 只枚举 HID 接口（不打开设备、不触发权限弹窗）；usb_hid_read 打开设备、
 * claim HID 接口、可选读取报告描述符概要，键盘走 USB HID Boot Protocol（只写类控制请求
 * SET_PROTOCOL boot / SET_IDLE 0，绝不写输出报告），在时间窗内连续读取中断 IN 报告并解码
 * 修饰键、键码、键名以及相对上一条报告的按下/松开键差分；非键盘只返回原始报告 hex。
 */
class UsbHidTool(private val context: Context, override val name: String) : Tool {
    override val description: String = when (name) {
        "usb_hid_list" -> "枚举 USB HID 接口（不打开设备、不触发权限弹窗）：返回 deviceId、VID/PID、产品名、是否已授权，以及每个 HID 接口的 subclass/protocol（boot_keyboard/boot_mouse/none）与中断 IN 端点；先用它找键盘/小键盘，再用 usb_hid_read 读取按键。"
        "usb_hid_read" -> "读取 USB HID 输入报告（键盘/小键盘/宏键盘/其他 HID 设备）。先 otg_request(permission=usb) 授权；键盘默认走 USB HID Boot Protocol（SET_PROTOCOL boot + SET_IDLE 0），按时间窗与报告数上限读出修饰键、按键名，以及与上一条报告对比的按下/松开键（pressedKeys/releasedKeys）；也可 decode=raw 返回原始报告 hex（含报告描述符解析出的 reportId 与各报告位长概要）。只读输入：仅发送必要的类控制请求（GET_IDLE/SET_IDLE/SET_PROTOCOL，结束前尽力恢复原 IDLE 与 Report 协议），不发送输出报告、不落盘。非键盘 HID 设备只给原始 hex，不解释语义；未收到报告时返回空列表与提示。"
        else -> "USB HID 工具"
    }
    override val parameters: JsonObject = when (name) {
        "usb_hid_list" -> schemaOf()
        else -> schemaOf(
            "device_id" to intParam("usb_hid_list 返回的 deviceId；与 vid_pid 二选一"),
            "vid_pid" to strParam("USB 设备 VID:PID（十六进制，如 046d:c31c）；多台同型号时改用 device_id"),
            "interface" to intParam("HID 接口索引（usb_hid_list 的 hidInterfaces[].index）；省略自动优先选 boot keyboard 接口，否则第一个 HID 接口"),
            "duration_ms" to intParam("读取窗口毫秒，默认 5000，范围 500-30000"),
            "max_reports" to intParam("最多记录报告数，默认 256，范围 1-1024"),
            "decode" to buildJsonObject {
                put("type", "string")
                put("description", "auto（默认，按报告描述符/接口判定，键盘走 boot 协议解码）| keyboard（强制按 boot 键盘解码）| raw（只返回原始报告 hex）")
                put("enum", JsonArray(listOf("auto", "keyboard", "raw").map { JsonPrimitive(it) }))
            },
        )
    }
    override val destructive = false

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        runCatching {
            when (name) {
                "usb_hid_list" -> hidList()
                "usb_hid_read" -> hidRead(args)
                else -> "ERROR: 未知工具 $name"
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private val usb: UsbManager?
        get() = context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private fun hidSubclassName(subclass: Int, protocol: Int): String = when {
        subclass == 1 && protocol == 1 -> "boot_keyboard"
        subclass == 1 && protocol == 2 -> "boot_mouse"
        else -> "none"
    }

    private fun hex16(value: Int): String = "0x%04x".format(Locale.ROOT, value)

    /* ------------------------------ usb_hid_list ----------------------- */

    private fun hidList(): String {
        val manager = usb ?: return "ERROR: USB 服务不可用"
        val hostSupported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        val devices = manager.deviceList.values.mapNotNull { device ->
            val hidInterfaces = (0 until device.interfaceCount).mapNotNull { index ->
                runCatching { device.getInterface(index) }.getOrNull()
                    ?.takeIf { it.interfaceClass == UsbConstants.USB_CLASS_HID }
                    ?.let { index to it }
            }
            if (hidInterfaces.isEmpty()) null else device to hidInterfaces
        }
        return buildJsonObject {
            put("status", "OK")
            put("usbHostSupported", hostSupported)
            put("count", devices.size)
            putJsonArray("devices") {
                devices.forEach { (device, hidInterfaces) ->
                    add(hidDeviceJson(manager, device, hidInterfaces))
                }
            }
            put(
                "note",
                if (devices.isEmpty()) {
                    "未发现 USB HID 设备：插好 OTG 转接头与键盘/小键盘后重试；也可用 usb_list 查看全部 USB 设备"
                } else {
                    "仅枚举接口，不打开设备、不触发权限弹窗"
                },
            )
        }.toString()
    }

    private fun hidDeviceJson(
        manager: UsbManager,
        device: UsbDevice,
        hidInterfaces: List<Pair<Int, UsbInterface>>,
    ): JsonObject = buildJsonObject {
        put("deviceId", device.deviceId)
        put("vid", hex16(device.vendorId))
        put("pid", hex16(device.productId))
        put("product", runCatching { device.productName }.getOrNull() ?: "")
        put("manufacturer", runCatching { device.manufacturerName }.getOrNull() ?: "")
        put("permission", runCatching { manager.hasPermission(device) }.getOrDefault(false))
        putJsonArray("hidInterfaces") {
            hidInterfaces.forEach { (index, iface) ->
                add(buildJsonObject {
                    put("index", index)
                    put("id", iface.id)
                    put("subclass", iface.interfaceSubclass)
                    put("protocol", iface.interfaceProtocol)
                    put("subclassName", hidSubclassName(iface.interfaceSubclass, iface.interfaceProtocol))
                    val ep = findInterruptIn(iface)
                    if (ep == null) {
                        put("interruptIn", JsonNull)
                    } else {
                        put("interruptIn", buildJsonObject {
                            put("address", "0x%02x".format(Locale.ROOT, ep.address))
                            put("maxPacketSize", ep.maxPacketSize)
                            put("interval", ep.interval)
                        })
                    }
                })
            }
        }
    }

    private fun findInterruptIn(iface: UsbInterface): UsbEndpoint? {
        for (e in 0 until iface.endpointCount) {
            val ep = runCatching { iface.getEndpoint(e) }.getOrNull() ?: continue
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                return ep
            }
        }
        return null
    }

    /* ------------------------------ usb_hid_read ----------------------- */

    private fun parseVidPid(raw: String): Pair<Int, Int>? {
        val parts = raw.trim().split(':')
        if (parts.size != 2) return null
        val vid = parts[0].trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: return null
        val pid = parts[1].trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: return null
        if (vid !in 0..0xFFFF || pid !in 0..0xFFFF) return null
        return vid to pid
    }

    private suspend fun hidRead(args: JsonObject): String {
        val manager = usb ?: return "ERROR: USB 服务不可用"
        val idArg = args.intArg("device_id")
        val vidPidArg = args.strArg("vid_pid")
        if (idArg == null && vidPidArg == null) {
            return "ERROR: 需要 device_id 或 vid_pid；先调用 usb_hid_list 查找 HID 设备"
        }
        if (idArg != null && vidPidArg != null) {
            return "ERROR: device_id 与 vid_pid 只能提供一个，请二选一"
        }
        val pair = if (vidPidArg != null) {
            parseVidPid(vidPidArg)
                ?: return "ERROR: vid_pid 格式无效，应为十六进制 VID:PID（如 046d:c31c）"
        } else null
        val interfaceArg = args.intArg("interface")
        val durationMs = (args.intArg("duration_ms") ?: 5000).also {
            require(it in 500..30000) { "duration_ms 范围 500-30000" }
        }
        val maxReports = (args.intArg("max_reports") ?: 256).also {
            require(it in 1..1024) { "max_reports 范围 1-1024" }
        }
        val decodeMode = (args.strArg("decode") ?: "auto").trim().lowercase()
        require(decodeMode in setOf("auto", "keyboard", "raw")) { "decode 仅支持 auto|keyboard|raw" }

        val matches = if (idArg != null) {
            manager.deviceList.values.filter { it.deviceId == idArg }
        } else {
            val (vid, pid) = pair!!
            manager.deviceList.values.filter { it.vendorId == vid && it.productId == pid }
        }
        if (matches.isEmpty()) return "ERROR: 未找到 USB 设备；先调用 usb_hid_list 查找 HID 设备"
        if (matches.size > 1) return "ERROR: 多个设备匹配 VID:PID，请使用 device_id"
        val device = matches.single()

        val hidInterfaces = (0 until device.interfaceCount).mapNotNull { index ->
            runCatching { device.getInterface(index) }.getOrNull()
                ?.takeIf { it.interfaceClass == UsbConstants.USB_CLASS_HID }
                ?.let { index to it }
        }
        val (ifaceIndex, iface) = if (interfaceArg != null) {
            val found = (0 until device.interfaceCount).mapNotNull { index ->
                runCatching { device.getInterface(index) }.getOrNull()?.let { index to it }
            }.firstOrNull { it.first == interfaceArg }
            if (found == null || found.second.interfaceClass != UsbConstants.USB_CLASS_HID) {
                return "ERROR: 接口 $interfaceArg 不存在或不是 HID 接口"
            }
            found
        } else {
            if (hidInterfaces.isEmpty()) {
                return "ERROR: 设备 ${device.deviceId} 没有 HID 接口；先 usb_hid_list 查看"
            }
            hidInterfaces.firstOrNull { it.second.interfaceSubclass == 1 && it.second.interfaceProtocol == 1 }
                ?: hidInterfaces.first()
        }

        if (!manager.hasPermission(device)) {
            return "ERROR: USB 设备尚未授权；先调用 otg_request(permission=usb)，再重试 usb_hid_read（device_id=${device.deviceId}）"
        }
        val connection = manager.openDevice(device)
            ?: return "ERROR: UsbManager.openDevice 失败；确认授权后重试"

        // 被本次调用修改过的接口状态，finally 中尽力恢复，避免影响后续调用或其他应用。
        var bootProtocol: Boolean? = null
        var bootProtocolError: String? = null
        val originalIdle = LinkedHashMap<Int, Int>()

        try {
            if (!connection.claimInterface(iface, true)) {
                return "ERROR: claimInterface 失败：HID 接口 ${iface.id} 被占用或系统拒绝"
            }
            currentCoroutineContext().ensureActive()

            // 先读报告描述符概要（失败不致命，只影响报告语义判定与 IDLE 恢复计划）。
            val descBuf = ByteArray(4096)
            val returned = runCatching {
                connection.controlTransfer(0x81, 0x06, 0x2200, iface.id, descBuf, descBuf.size, 1000)
            }.getOrDefault(-1)
            val descriptor: HidDescriptor? = if (returned > 0) {
                HidReportDescriptor.parse(descBuf.copyOf(min(returned, descBuf.size)))
            } else null

            // 回读受影响 Report ID 的原 IDLE 值（高字节 duration，低字节 Report ID）供 finally 恢复；
            // 描述符未知、无法确定 ID 集合或全部回读失败时跳过 SET_IDLE，避免改了无法恢复的状态。
            val idleIds = HidControl.idleReportIds(
                descriptorKnown = descriptor != null,
                hasReportIds = descriptor?.hasReportIds == true,
                reportIds = descriptor?.reports?.keys ?: emptySet(),
            )
            for (reportId in idleIds) {
                runCatching {
                    val idleBuf = ByteArray(1)
                    val got = connection.controlTransfer(0xA1, 0x02, HidControl.getIdleValue(reportId), iface.id, idleBuf, 1, 1000)
                    if (got >= 1) originalIdle[reportId] = idleBuf[0].toInt() and 0xFF
                }
            }

            // SET_IDLE(0)：仅在输入报告变化时上报；只对成功回读到原值的 Report ID 下发；失败不致命。
            currentCoroutineContext().ensureActive()
            for (reportId in originalIdle.keys) {
                runCatching { connection.controlTransfer(0x21, 0x0A, HidControl.setIdleValue(0, reportId), iface.id, ByteArray(0), 0, 1000) }
            }

            val endpoint = findInterruptIn(iface)
                ?: return "ERROR: 该 HID 接口没有中断 IN 端点（可能只支持输出或报告走控制端点）"

            if (endpoint.maxPacketSize > 4096) {
                return "ERROR: 中断端点 maxPacketSize=${endpoint.maxPacketSize} 字节，超出 4096 字节上限"
            }
            // 按规范用 max(8, maxPacketSize) 作为单次读取缓冲与长度；不做跨包重组。
            val bufSize = minOf(4096, maxOf(8, endpoint.maxPacketSize))

            val interfaceIsBootKeyboard =
                iface.interfaceSubclass == 1 && iface.interfaceProtocol == 1
            var keyboardMode = decodeMode == "keyboard" ||
                (decodeMode == "auto" && (descriptor?.isKeyboard == true || interfaceIsBootKeyboard))

            var degradedToRaw = false
            if (keyboardMode) {
                currentCoroutineContext().ensureActive()
                val result = runCatching {
                    connection.controlTransfer(0x21, 0x0B, 0, iface.id, ByteArray(0), 0, 1000)
                }
                val value = result.getOrNull()
                if (value != null && value >= 0) {
                    bootProtocol = true
                } else {
                    bootProtocol = false
                    bootProtocolError = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                        ?: "SET_PROTOCOL 失败（返回 $value）"
                    if (decodeMode == "keyboard") {
                        return "ERROR: SET_PROTOCOL(boot) 失败（$bootProtocolError）；该 HID 接口不支持 Boot 协议键盘模式，可改用 decode=raw 查看原始报告"
                    }
                    keyboardMode = false
                    degradedToRaw = true
                }
            }

            val start = SystemClock.elapsedRealtime()
            val deadline = start + durationMs
            val buf = ByteArray(bufSize)
            val reports = ArrayList<JsonObject>()
            val keyboardStream = HidKeyboardStream()
            var consecutiveErrors = 0
            var readAborted = false

            while (reports.size < maxReports) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                if (now >= deadline) break
                val remaining = (deadline - now).coerceAtLeast(1L)
                val timeout = min(250L, remaining).toInt().coerceAtLeast(1)
                val n: Int
                try {
                    n = connection.bulkTransfer(endpoint, buf, bufSize, timeout)
                    // 仅在正常返回（含超时等负值）后清零连续异常计数。
                    consecutiveErrors = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 连续异常（常见于设备拔出/连接失效）达阈值即提前结束，避免空转到窗口末尾。
                    consecutiveErrors++
                    if (consecutiveErrors >= 5) {
                        readAborted = true
                        break
                    }
                    continue
                }
                if (n <= 0) continue
                val tMs = (SystemClock.elapsedRealtime() - start).toInt()
                val len = min(n, buf.size)
                val hex = (0 until len).joinToString("") {
                    "%02x".format(Locale.ROOT, buf[it].toInt() and 0xFF)
                }
                reports.add(buildJsonObject {
                    put("tMs", tMs)
                    put("len", len)
                    put("hex", hex)
                    if (keyboardMode) {
                        val sr = keyboardStream.accept(buf, len)
                        if (!sr.invalid) {
                            val decoded = sr.decoded
                            if (decoded != null) {
                                putJsonArray("modifiers") {
                                    decoded.modifiers.forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("keyCodes") {
                                    decoded.keyCodes.forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("keys") {
                                    decoded.keys.forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("pressedKeys") {
                                    sr.pressed.forEach { add(JsonPrimitive(HidKeyboard.keyName(it))) }
                                }
                                putJsonArray("releasedKeys") {
                                    sr.released.forEach { add(JsonPrimitive(HidKeyboard.keyName(it))) }
                                }
                                put("rollover", decoded.rollover)
                            }
                        }
                    } else if (descriptor?.hasReportIds == true && len >= 1) {
                        put("reportId", buf[0].toInt() and 0xFF)
                    }
                })
            }

            val elapsedMs = SystemClock.elapsedRealtime() - start
            return buildJsonObject {
                put("status", "OK")
                put("deviceId", device.deviceId)
                put("vid", hex16(device.vendorId))
                put("pid", hex16(device.productId))
                put("interface", buildJsonObject {
                    put("index", ifaceIndex)
                    put("subclass", iface.interfaceSubclass)
                    put("protocol", iface.interfaceProtocol)
                    put("subclassName", hidSubclassName(iface.interfaceSubclass, iface.interfaceProtocol))
                })
                put("decode", if (keyboardMode) "keyboard" else "raw")
                if (bootProtocol != null) {
                    put("bootProtocol", bootProtocol == true)
                    if (bootProtocolError != null) put("bootProtocolError", bootProtocolError)
                } else {
                    // 未尝试 SET_PROTOCOL（raw 或非键盘）时字段仍存在，类型为 boolean|null。
                    put("bootProtocol", JsonNull)
                }
                put(
                    "descriptor",
                    descriptor?.let { descriptorJson(it) } ?: JsonNull,
                )
                put("durationMs", durationMs)
                put("elapsedMs", elapsedMs)
                put("reportCount", reports.size)
                putJsonArray("reports") { reports.forEach { add(it) } }
                val notes = ArrayList<String>()
                if (degradedToRaw) {
                    notes.add("SET_PROTOCOL(boot) 失败，已降级为原始报告（raw）输出")
                }
                if (readAborted) {
                    notes.add("连续读取异常，设备可能已断开，提前结束读取窗口")
                }
                if (reports.isEmpty()) {
                    notes.add("窗口内未收到 HID 输入报告：确认设备已连接并在读取窗口内按键；部分设备需先按一次键才开始上报")
                    put("guide", "可增大 duration_ms 或先 usb_hid_list 确认接口；若设备不是 HID 键盘，用 decode=raw 查看原始报告")
                }
                if (notes.isNotEmpty()) put("note", notes.joinToString("；"))
            }.toString()
        } finally {
            // 尽力恢复被本次调用改动的接口状态：boot 模式切回 Report 协议（1），各 Report ID 的 IDLE 写回原值。
            if (bootProtocol == true) {
                runCatching { connection.controlTransfer(0x21, 0x0B, 1, iface.id, ByteArray(0), 0, 1000) }
            }
            for ((reportId, idle) in originalIdle) {
                runCatching { connection.controlTransfer(0x21, 0x0A, HidControl.setIdleValue(idle, reportId), iface.id, ByteArray(0), 0, 1000) }
            }
            runCatching { connection.releaseInterface(iface) }
            runCatching { connection.close() }
        }
    }

    private fun descriptorJson(descriptor: HidDescriptor): JsonObject = buildJsonObject {
        put("usagePage", descriptor.usagePage)
        put("usage", descriptor.usage)
        put("isKeyboard", descriptor.isKeyboard)
        put("isMouse", descriptor.isMouse)
        put("hasReportIds", descriptor.hasReportIds)
        put("reports", buildJsonObject {
            descriptor.reports.forEach { (id, bits) ->
                put(id.toString(), buildJsonObject {
                    put("inputBits", bits.inputBits)
                    put("outputBits", bits.outputBits)
                    put("featureBits", bits.featureBits)
                })
            }
        })
    }
}
