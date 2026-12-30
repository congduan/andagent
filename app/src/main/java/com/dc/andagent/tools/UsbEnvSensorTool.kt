package com.dc.andagent.tools

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.min

/**
 * USB TEMPer 系列温湿度计（HID 型号）只读工具。
 *
 * list 仅枚举候选设备（不打开设备、不触发权限弹窗）；read 打开并 claim 接口后发送
 * 固件查询与数据查询两条 8 字节 HID 输出报告（有中断 OUT 端点时走中断传输，否则回落到
 * 控制传输 SET_REPORT），读取中断 IN 报告并按固件前缀解算表换算温湿度。
 * 只读：不写设备配置、不改设置、不落盘、不联网。
 */
class UsbEnvSensorTool(private val context: Context) : Tool {
    override val name = "usb_env_sensor"
    override val description = "读取 USB 温湿度计（TEMPer 系列 HID 型号，VID:PID 0c45:7401、0c45:7402、413d:2107）的温湿度读数。action=list（默认）枚举候选设备（不打开设备、不触发权限弹窗）：返回 deviceId、VID/PID、产品名、厂商名、是否已授权、型号家族 family（temper_hid 可读取 | temper_serial 串口版不支持本工具，请改用 usb_serial）以及每个接口的 index/id/class/subclass/protocol 与中断 IN、中断 OUT 端点；先用它确认设备。action=read 先 otg_request(permission=usb) 授权，再打开设备并 claim 接口，依次发送两条 8 字节 HID 输出报告（固件查询 01 86 ff 01 00 00 00 00、数据查询 01 80 33 01 00 00 00 00；接口有中断 OUT 端点时用中断传输，否则回落到控制传输 SET_REPORT），每次查询后持续读中断 IN 报告直到 200ms 内无新报告或 timeout_ms 到期；先取固件标识（0 字节直接报错，1..8 字节最多重试 10 次，10 次后仍不足按已收字节解析），再按固件前缀选解算表：16 位大端有符号数除以 256 或 100，TEMPer1F_H1V1.5F 按 SHT20 公式换算，0x4E 0x20 视为无传感器；输出 action、deviceId、vid、pid、product、manufacturer、interface、outputReport（interruptOut | controlSetReport | mixed）、firmware、firmwareHex、recognized、profile、internalTemperatureC、internalHumidityPct、externalTemperatureC、externalHumidityPct、dataHex、timeoutMs、elapsedMs、guide 与 limits；单一探头型号没有的字段为 null，固件不在已知解算表时 recognized=false、数值全为 null，只给 firmware、firmwareHex 与 dataHex。device_id 与 vid_pid 二选一，均省略时要求恰好一台 TEMPer HID 设备；可用 interface 指定接口索引，timeout_ms 为每次查询的总等待上限（默认 2000，范围 200-10000）。只读取温湿度并必须发送上述两条厂商输出报告：不写设备配置、不改设置、不落盘、不联网；每次调用只取一次瞬时读数。串口版 TEMPer（1a86:5523、1a86:e025）不走本工具，请用 usb_serial。错误路径：action 非法、跨动作混传参数、device_id 与 vid_pid 同时给出或格式非法、设备未找到或多台未指定、非 TEMPer HID 型号、未授权、openDevice 或 claimInterface 失败、接口无中断 IN 端点、输出报告发送失败、固件或数据无应答均返回 ERROR 开头的中文错误。协议按公开资料整理、未在本机真机验证；读数受探头精度与 USB 插头自热影响，仅供玩机与个人参考。"
    override val parameters = schemaOf(
        "action" to strParam("action：list（默认）枚举 TEMPer 系列 USB 候选设备（不打开设备、不触发权限弹窗） | read 读取已授权 TEMPer HID 设备的温湿度"),
        "device_id" to intParam("read 可选：usb_env_sensor(action=list) 返回的 deviceId；与 vid_pid 二选一"),
        "vid_pid" to strParam("read 可选：USB 设备 VID:PID（4 位十六进制，如 0c45:7402）；多台同型号时改用 device_id"),
        "interface" to intParam("read 可选：接口索引（候选设备 interfaces[].index）；省略时优先选带中断 IN 端点的 HID 接口"),
        "timeout_ms" to intParam("read 可选：每次查询等待报告的总上限毫秒，默认 2000，范围 200-10000"),
    )
    override val destructive = false

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        runCatching {
            val parsed = UsbTempSensorRules.parseArgs(
                args["action"],
                args["device_id"],
                args["vid_pid"],
                args["interface"],
                args["timeout_ms"],
            )
            if (parsed.error != null) return@runCatching parsed.error
            val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: return@runCatching "ERROR: USB 服务不可用"
            when (parsed.action) {
                UsbTempSensorRules.ACTION_LIST -> listAction(manager)
                else -> readAction(manager, parsed)
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun hex16(value: Int): String = "0x%04x".format(Locale.ROOT, value)

    private fun findInterruptIn(iface: UsbInterface): UsbEndpoint? {
        for (e in 0 until iface.endpointCount) {
            val ep = runCatching { iface.getEndpoint(e) }.getOrNull() ?: continue
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                return ep
            }
        }
        return null
    }

    private fun findInterruptOut(iface: UsbInterface): UsbEndpoint? {
        for (e in 0 until iface.endpointCount) {
            val ep = runCatching { iface.getEndpoint(e) }.getOrNull() ?: continue
            if (ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                return ep
            }
        }
        return null
    }

    private fun endpointJson(ep: UsbEndpoint?): JsonElement =
        if (ep == null) {
            JsonNull
        } else {
            buildJsonObject {
                put("address", "0x%02x".format(Locale.ROOT, ep.address))
                put("maxPacketSize", ep.maxPacketSize)
                put("interval", ep.interval)
            }
        }

    /* ------------------------------- list ------------------------------- */

    private fun listAction(manager: UsbManager): String {
        val hostSupported = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        }.getOrDefault(false)
        val devices = manager.deviceList.values.filter {
            UsbTempSensorRules.familyOf(it.vendorId, it.productId) != null
        }
        return buildJsonObject {
            put("status", "OK")
            put("action", UsbTempSensorRules.ACTION_LIST)
            put("usbHostSupported", hostSupported)
            put("count", devices.size)
            putJsonArray("devices") {
                devices.forEach { device ->
                    add(buildJsonObject {
                        put("deviceId", device.deviceId)
                        put("vid", hex16(device.vendorId))
                        put("pid", hex16(device.productId))
                        put("product", runCatching { device.productName }.getOrNull() ?: "")
                        put("manufacturer", runCatching { device.manufacturerName }.getOrNull() ?: "")
                        put("permission", runCatching { manager.hasPermission(device) }.getOrDefault(false))
                        put("family", UsbTempSensorRules.familyOf(device.vendorId, device.productId))
                        putJsonArray("interfaces") {
                            val interfaces = (0 until device.interfaceCount).mapNotNull { idx ->
                                runCatching { device.getInterface(idx) }.getOrNull()?.let { idx to it }
                            }
                            interfaces.forEach { (index, iface) ->
                                add(buildJsonObject {
                                    put("index", index)
                                    put("id", iface.id)
                                    put("class", iface.interfaceClass)
                                    put("subclass", iface.interfaceSubclass)
                                    put("protocol", iface.interfaceProtocol)
                                    put("interruptIn", endpointJson(findInterruptIn(iface)))
                                    put("interruptOut", endpointJson(findInterruptOut(iface)))
                                })
                            }
                        }
                    })
                }
            }
            put(
                "note",
                if (devices.isEmpty()) {
                    "未发现 TEMPer 系列 USB 设备：确认 OTG 连接与供电后重试；也可用 usb_list 查看全部 USB 设备"
                } else {
                    "仅枚举候选设备，不打开设备、不触发权限弹窗"
                },
            )
            put("guide", UsbTempSensorRules.guideList(devices.size))
            putEnvLimits()
        }.toString()
    }

    /* ------------------------------- read ------------------------------- */

    private suspend fun readAction(manager: UsbManager, parsed: UsbEnvArgs): String {
        val allDevices = manager.deviceList.values
        val device: UsbDevice = when {
            parsed.deviceId != null -> {
                val found = allDevices.firstOrNull { it.deviceId == parsed.deviceId }
                    ?: return "ERROR: 未找到 device_id 对应的 USB 设备"
                val family = UsbTempSensorRules.familyOf(found.vendorId, found.productId)
                if (family != UsbTempSensorRules.FAMILY_HID) {
                    val vp = UsbTempSensorRules.normalizeVidPid(found.vendorId, found.productId)
                    return "ERROR: 设备 ${found.deviceId}（$vp）不是 TEMPer HID 型号，不支持读取；串口版请用 usb_serial"
                }
                found
            }
            parsed.vidPid != null -> {
                val vidPid = parsed.vidPid
                val pair = UsbTempSensorRules.parseVidPid(vidPid)
                    ?: return "ERROR: vid_pid 需为 xxxx:yyyy 的十六进制 VID:PID（4 位十六进制，如 0c45:7402）"
                val matches = allDevices.filter { it.vendorId == pair.first && it.productId == pair.second }
                if (matches.isEmpty()) {
                    return "ERROR: 未找到 VID:PID 为 $vidPid 的 USB 设备"
                }
                if (matches.size > 1) {
                    return "ERROR: 多个设备匹配 VID:PID $vidPid，请使用 device_id"
                }
                val family = UsbTempSensorRules.familyOf(pair.first, pair.second)
                if (family == UsbTempSensorRules.FAMILY_SERIAL) {
                    return "ERROR: $vidPid 是串口版 TEMPer（非 HID），请改用 usb_serial"
                }
                if (family != UsbTempSensorRules.FAMILY_HID) {
                    return "ERROR: $vidPid 不是 TEMPer HID 型号（0c45:7401、0c45:7402、413d:2107），不支持读取"
                }
                matches.single()
            }
            else -> {
                val hids = allDevices.filter {
                    UsbTempSensorRules.familyOf(it.vendorId, it.productId) == UsbTempSensorRules.FAMILY_HID
                }
                if (hids.isEmpty()) {
                    return "ERROR: 未发现 TEMPer HID 设备；先 usb_env_sensor(action=list) 查看候选，确认 OTG 连接后重试"
                }
                if (hids.size > 1) {
                    val ids = hids.map { it.deviceId }.joinToString(",")
                    return "ERROR: 发现多台 TEMPer 设备，请用 device_id 指定（候选：$ids）"
                }
                hids.single()
            }
        }

        val allInterfaces = (0 until device.interfaceCount).mapNotNull { idx ->
            runCatching { device.getInterface(idx) }.getOrNull()?.let { idx to it }
        }
        val (ifaceIndex, iface) = if (parsed.interfaceIndex != null) {
            val found = allInterfaces.firstOrNull { it.first == parsed.interfaceIndex }
            if (found == null || findInterruptIn(found.second) == null) {
                return "ERROR: 接口 ${parsed.interfaceIndex} 不存在或没有中断 IN 端点"
            }
            found
        } else {
            val withIn = allInterfaces.filter { findInterruptIn(it.second) != null }
            withIn.firstOrNull { it.second.interfaceClass == UsbConstants.USB_CLASS_HID }
                ?: withIn.firstOrNull()
                ?: return "ERROR: 设备 ${device.deviceId} 没有带中断 IN 端点的接口，无法读取"
        }

        val inEp = findInterruptIn(iface)!!
        val outEp = findInterruptOut(iface)

        if (!manager.hasPermission(device)) {
            return "ERROR: USB 设备尚未授权；先调用 otg_request(permission=usb)，再重试 usb_env_sensor(action=read)"
        }
        val connection = manager.openDevice(device)
            ?: return "ERROR: UsbManager.openDevice 失败；确认授权后重试"

        try {
            if (!connection.claimInterface(iface, true)) {
                return "ERROR: claimInterface 失败：接口 ${iface.id} 被占用或系统拒绝"
            }
            currentCoroutineContext().ensureActive()

            val startMs = SystemClock.elapsedRealtime()
            val bufSize = min(4096, maxOf(8, inEp.maxPacketSize))
            val buf = ByteArray(bufSize)

            fun send(payload: ByteArray): String? {
                if (outEp != null) {
                    val sent = runCatching { connection.bulkTransfer(outEp, payload, 8, 1000) }.getOrDefault(-1)
                    if (sent == 8) return "interruptOut"
                }
                val sent = runCatching {
                    connection.controlTransfer(
                        0x21,
                        0x09,
                        UsbTempSensorRules.SET_REPORT_VALUE,
                        iface.id,
                        payload,
                        8,
                        1000,
                    )
                }.getOrDefault(-1)
                return if (sent >= 0) "controlSetReport" else null
            }

            suspend fun collect(timeoutMs: Int): Pair<ByteArray, Boolean> {
                val start = SystemClock.elapsedRealtime()
                var lastDataAt = start
                val out = ByteArrayOutputStream()
                var consecutiveErrors = 0
                var aborted = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - start
                    if (elapsed >= timeoutMs || now - lastDataAt >= UsbTempSensorRules.IDLE_MS) break
                    val remaining = timeoutMs - elapsed
                    val timeoutSlice = min(200L, remaining).coerceAtLeast(1L).toInt()
                    val n: Int
                    try {
                        n = connection.bulkTransfer(inEp, buf, bufSize, timeoutSlice)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        consecutiveErrors++
                        if (consecutiveErrors >= 5) {
                            aborted = true
                            break
                        }
                        continue
                    }
                    if (n > 0) {
                        out.write(buf, 0, min(n, buf.size))
                        lastDataAt = SystemClock.elapsedRealtime()
                        consecutiveErrors = 0
                    } else {
                        consecutiveErrors = 0
                    }
                }
                return out.toByteArray() to aborted
            }

            var firmwareBytes = ByteArray(0)
            var firmwarePath: String? = null
            var abortedAny = false
            for (attempt in 1..UsbTempSensorRules.MAX_FIRMWARE_ATTEMPTS) {
                val path = send(UsbTempSensorRules.FIRMWARE_QUERY)
                    ?: return "ERROR: 发送固件查询失败（中断传输与控制传输 SET_REPORT 均失败）"
                firmwarePath = path
                val (bytes, aborted) = collect(parsed.timeoutMs)
                if (aborted) abortedAny = true
                if (bytes.isEmpty()) {
                    return "ERROR: 未收到固件应答（设备无响应或不是 TEMPer 温湿度计）"
                }
                firmwareBytes = bytes
                if (bytes.size > 8) break
            }

            val dataPath = send(UsbTempSensorRules.DATA_QUERY)
                ?: return "ERROR: 发送数据查询失败（中断传输与控制传输 SET_REPORT 均失败）"
            val (dataBytes, dataAborted) = collect(parsed.timeoutMs)
            if (dataAborted) abortedAny = true
            if (dataBytes.isEmpty()) {
                return "ERROR: 未收到温湿度数据应答（timeout_ms=${parsed.timeoutMs} 内没有输入报告）"
            }

            val outputReport = if (firmwarePath == dataPath) firmwarePath!! else "mixed"
            val firmware = UsbTempSensorRules.sanitizeFirmware(firmwareBytes)
            val reading = UsbTempSensorRules.parseReading(firmware, dataBytes)
            val elapsedMs = SystemClock.elapsedRealtime() - startMs

            return buildJsonObject {
                put("status", "OK")
                put("action", UsbTempSensorRules.ACTION_READ)
                put("deviceId", device.deviceId)
                put("vid", hex16(device.vendorId))
                put("pid", hex16(device.productId))
                put("product", runCatching { device.productName }.getOrNull() ?: "")
                put("manufacturer", runCatching { device.manufacturerName }.getOrNull() ?: "")
                putJsonObject("interface") {
                    put("index", ifaceIndex)
                    put("id", iface.id)
                    put("class", iface.interfaceClass)
                    put("subclass", iface.interfaceSubclass)
                    put("protocol", iface.interfaceProtocol)
                }
                put("outputReport", outputReport)
                put("firmware", reading.firmware)
                put("firmwareHex", UsbTempSensorRules.hexOf(firmwareBytes))
                put("recognized", reading.recognized)
                if (reading.profileLabel == null) {
                    put("profile", JsonNull)
                } else {
                    put("profile", reading.profileLabel)
                }
                putEnvNullableNumber("internalTemperatureC", reading.internalTemperatureC)
                putEnvNullableNumber("internalHumidityPct", reading.internalHumidityPct)
                putEnvNullableNumber("externalTemperatureC", reading.externalTemperatureC)
                putEnvNullableNumber("externalHumidityPct", reading.externalHumidityPct)
                put("dataHex", UsbTempSensorRules.hexOf(dataBytes))
                put("timeoutMs", parsed.timeoutMs)
                put("elapsedMs", elapsedMs)
                put("guide", UsbTempSensorRules.guideRead(reading.recognized, reading.firmware))
                putEnvLimits()
                if (abortedAny) put("note", "读取中断，设备可能已断开")
            }.toString()
        } finally {
            runCatching { connection.releaseInterface(iface) }
            runCatching { connection.close() }
        }
    }
}

private fun JsonObjectBuilder.putEnvLimits() {
    putJsonArray("limits") { UsbTempSensorRules.limits().forEach { add(JsonPrimitive(it)) } }
}

private fun JsonObjectBuilder.putEnvNullableNumber(key: String, value: Double?) {
    if (value == null) put(key, JsonNull) else put(key, UsbTempSensorRules.round2(value))
}
