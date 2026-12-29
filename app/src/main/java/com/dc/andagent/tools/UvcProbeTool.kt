package com.dc.andagent.tools

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale

/**
 * R167：USB 外接 UVC 摄像头能力探测（只读）。
 *
 * 只读取 USB 配置描述符（标准 GET_DESCRIPTOR），不 claim 接口、不发送 UVC 类控制请求、
 * 不取流、不改摄像头参数、不落盘。
 */
class UvcProbeTool(private val context: Context) : Tool {
    override val name = "usb_uvc_probe"
    override val description = "探测 USB 外接 UVC 摄像头能力（只读）：action=list 枚举带 USB 视频类（class 0x0E）接口的设备（deviceId/VID/PID/产品名/是否已授权/各视频接口的 subclass 为 video_control 或 video_streaming）；action=probe（默认）先 otg_request(permission=usb) 授权，再打开设备用控制传输读取原始 USB 配置描述符并解析：UVC 版本 bcdUvc、时钟频率、输入终端/输出终端/选择器/处理单元/扩展单元（含摄像头终端对焦参数与控制位名（焦距为设备自定义单位原始值）、处理单元控制位名）、每个视频流接口与 alternate setting 的格式（未压缩 GUID 与位深、MJPEG、MPEG2TS、DV、frame-based、stream-based 等）与帧（分辨率、离散或连续帧率区间、码率、默认帧间隔、静帧/固定帧率能力），并给出可行性 feasibility（bulk_capture_possible 有 bulk IN 端点可尝试取流 / isochronous_only 只有等时端点本机无法取流 / no_streaming_endpoint / no_uvc_interface）与说明 feasibilityNote。只读：不 claim 接口、不发送任何 UVC 类控制请求、不取流、不改摄像头参数、不落盘；Android UsbDeviceConnection 没有等时传输 API，等时端点设备只能报告能力；解析按 UVC 1.1/1.5 常见 VC/VS 描述符，未识别子类型（如 H264 0x13/0x14、VP8 等）只计入 warnings；结果仅反映设备自报描述符，不代表实际出图质量或兼容性。"
    override val parameters = schemaOf(
        "action" to strParam("list 列出 UVC 视频类候选设备（不打开设备、不触发权限弹窗）| probe（默认）读取指定（或唯一）UVC 摄像头的 USB 配置描述符并解析视频能力"),
        "device_id" to intParam("usb_uvc_probe(action=list) 返回的 deviceId；与 vid_pid 二选一，均省略时要求只有唯一 UVC 设备"),
        "vid_pid" to strParam("USB 设备 VID:PID（4 位十六进制冒号分隔，如 046d:0825）；多台同型号时改用 device_id"),
    )
    override val destructive = false

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        runCatching {
            val parsed = UvcDescriptor.parseArgs(args)
            if (parsed.error != null) {
                "ERROR: ${parsed.error}"
            } else if (parsed.action == "list") {
                listAction()
            } else {
                probeAction(parsed)
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /* ------------------------------- list ------------------------------- */

    private fun listAction(): String {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return "ERROR: USB 服务不可用"
        val usbHostSupported = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        }.getOrDefault(false)
        val devices = runCatching { usb.deviceList.values.toList() }.getOrDefault(emptyList())
        val videoDevices = devices.filter { device ->
            deviceInterfaces(device).any { it.first.interfaceClass == 0x0E }
        }
        val note = if (videoDevices.isEmpty()) {
            "未发现 USB 视频类（UVC）设备：插好 OTG 转接头与摄像头后重试；也可用 usb_list 查看全部 USB 设备"
        } else {
            "仅枚举接口，不打开设备、不触发权限弹窗"
        }
        return buildJsonObject {
            put("status", "OK")
            put("usbHostSupported", usbHostSupported)
            put("count", videoDevices.size)
            putJsonArray("devices") {
                videoDevices.forEach { device ->
                    add(buildJsonObject {
                        put("deviceId", runCatching { device.deviceId }.getOrDefault(0))
                        put("vid", hexVid(runCatching { device.vendorId }.getOrDefault(0)))
                        put("pid", hexVid(runCatching { device.productId }.getOrDefault(0)))
                        put("product", runCatching { device.productName }.getOrNull() ?: "")
                        put("manufacturer", runCatching { device.manufacturerName }.getOrNull() ?: "")
                        put("permission", runCatching { usb.hasPermission(device) }.getOrDefault(false))
                        putJsonArray("interfaces") {
                            deviceInterfaces(device)
                                .filter { it.first.interfaceClass == 0x0E }
                                .forEach { (iface, index) ->
                                add(buildJsonObject {
                                    put("index", index)
                                    put("id", iface.id)
                                    put("subclass", iface.interfaceSubclass)
                                    put("subclassName", subclassName(iface.interfaceSubclass))
                                    put("protocol", iface.interfaceProtocol)
                                })
                            }
                        }
                    })
                }
            }
            put("note", note)
        }.toString()
    }

    private fun deviceInterfaces(device: UsbDevice): List<Pair<android.hardware.usb.UsbInterface, Int>> {
        val out = ArrayList<Pair<android.hardware.usb.UsbInterface, Int>>()
        val count = runCatching { device.interfaceCount }.getOrDefault(0)
        for (i in 0 until count) {
            val iface = runCatching { device.getInterface(i) }.getOrNull() ?: continue
            out.add(iface to i)
        }
        return out
    }

    private fun subclassName(subclass: Int): String = when (subclass) {
        1 -> "video_control"
        2 -> "video_streaming"
        else -> "unknown"
    }

    /* ------------------------------- probe ------------------------------ */

    @Suppress("DEPRECATION")
    private fun probeAction(parsed: UvcArgs): String {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return "ERROR: USB 服务不可用"
        val devices = runCatching { manager.deviceList.values.toList() }.getOrDefault(emptyList())
        val uvcDevices = devices.filter { device ->
            deviceInterfaces(device).any { it.first.interfaceClass == 0x0E }
        }
        val candidates = uvcDevices.map { device ->
            UvcCandidate(
                deviceId = runCatching { device.deviceId }.getOrDefault(0),
                vid = runCatching { device.vendorId }.getOrDefault(0),
                pid = runCatching { device.productId }.getOrDefault(0),
            )
        }
        val selection = UvcDescriptor.selectCandidate(candidates, parsed.deviceId, parsed.vidPid)
        if (selection.error != null) return "ERROR: ${selection.error}"
        val id = selection.deviceId ?: return "ERROR: 未发现 USB 视频类（UVC）设备"
        val device = devices.firstOrNull {
            runCatching { it.deviceId }.getOrDefault(0) == id
        } ?: return "ERROR: 未找到 USB 设备（deviceId=$id）"
        if (!runCatching { manager.hasPermission(device) }.getOrDefault(false)) {
            return "ERROR: USB 设备尚未授权；先 otg_request(permission=usb)（deviceId=${device.deviceId}）"
        }
        val conn = manager.openDevice(device)
            ?: return "ERROR: 打开 USB 设备失败（可能被系统驱动占用）"
        try {
            val head = ByteArray(9)
            val n = conn.controlTransfer(0x80, 0x06, 0x0200, 0, head, 9, 1500)
            if (n < 9) return "ERROR: 读取配置描述符失败（返回 $n 字节）"
            val total = (head[2].toInt() and 0xFF) or ((head[3].toInt() and 0xFF) shl 8)
            if (total > 16384) {
                return "ERROR: 配置描述符过长（$total 字节，超过 16384 上限）"
            }
            if (total < 9) {
                return "ERROR: 配置描述符长度非法（$total 字节）"
            }
            val buf = ByteArray(total)
            val got = conn.controlTransfer(0x80, 0x06, 0x0200, 0, buf, total, 1500)
            if (got < total) {
                return "ERROR: 读取配置描述符不完整（$got/$total 字节）"
            }
            val parsedBuf = UvcDescriptor.parse(buf)
            if (!parsedBuf.ok || parsedBuf.report == null) {
                return "ERROR: 解析配置描述符失败：${parsedBuf.error}"
            }
            return reportJson(device, parsedBuf.report)
        } finally {
            runCatching { conn.close() }
        }
    }

    private fun reportJson(device: UsbDevice, report: UvcReport): String {
        val product = runCatching { device.productName }.getOrNull() ?: ""
        return buildJsonObject {
            put("status", "OK")
            put("deviceId", runCatching { device.deviceId }.getOrDefault(0))
            put("vid", hexVid(runCatching { device.vendorId }.getOrDefault(0)))
            put("pid", hexVid(runCatching { device.productId }.getOrDefault(0)))
            put("product", product)
            put("configuration", buildJsonObject {
                put("configValue", report.configValue)
                put("numInterfaces", report.numInterfaces)
                put("selfPowered", report.selfPowered)
                put("remoteWakeup", report.remoteWakeup)
                put("maxPowerMa", report.maxPowerMa)
            })
            val control = report.control
            val header = control?.header
            if (control == null || header == null) {
                put("control", JsonNull)
            } else {
                put("control", buildJsonObject {
                    put("bcdUvc", header.bcdUvc)
                    put("bcdUvcText", header.bcdUvcText)
                    put("totalLength", header.totalLength)
                    put("clockFrequencyHz", header.clockFrequencyHz)
                    putJsonArray("interfacesInCollection") {
                        header.interfacesInCollection.forEach { add(JsonPrimitive(it)) }
                    }
                    putJsonArray("terminals") {
                        control.terminals.forEach { t ->
                            add(buildJsonObject {
                                put("id", t.id)
                                put("kind", t.kind)
                                put("terminalType", t.terminalType)
                                put("terminalTypeName", t.terminalTypeName)
                                put("assocId", t.assocId)
                                putNullable("sourceId", t.sourceId)
                                putNullable("focalMin", t.focalMin)
                                putNullable("focalMax", t.focalMax)
                                putNullable("ocular", t.ocular)
                                putJsonArray("controlBits") {
                                    t.controlBits.forEach { add(JsonPrimitive(it)) }
                                }
                            })
                        }
                    }
                    putJsonArray("units") {
                        control.units.forEach { u ->
                            add(buildJsonObject {
                                put("id", u.id)
                                put("kind", u.kind)
                                putJsonArray("sourceIds") {
                                    u.sourceIds.forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("controlBits") {
                                    u.controlBits.forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("controlBitIndexes") {
                                    u.controlBitIndexes.forEach { add(JsonPrimitive(it)) }
                                }
                                putNullable("multiplier", u.multiplier)
                                putNullable("guid", u.guid)
                                putNullable("videoStandards", u.videoStandards)
                            })
                        }
                    }
                })
            }
            putJsonArray("streaming") {
                report.streaming.forEach { s ->
                    add(buildJsonObject {
                        put("interfaceNumber", s.interfaceNumber)
                        put("altSetting", s.altSetting)
                        put("endpointAddress", s.endpointAddress)
                        put("endpointTransferType", s.endpointTransferType)
                        put("bmInfo", s.bmInfo)
                        put("terminalLink", s.terminalLink)
                        put("stillCaptureMethod", s.stillCaptureMethod)
                        put("triggerSupport", s.triggerSupport)
                        put("triggerUsage", s.triggerUsage)
                        put("formatCount", s.formatCount)
                        putJsonArray("formats") {
                            s.formats.forEach { f ->
                                add(buildJsonObject {
                                    put("formatIndex", f.formatIndex)
                                    put("formatType", f.formatType)
                                    put("formatName", f.formatName)
                                    putNullable("guid", f.guid)
                                    putNullable("bitsPerPixel", f.bitsPerPixel)
                                    putNullable("colorPrimaries", f.colorPrimaries)
                                    putNullable("transferCharacteristics", f.transferCharacteristics)
                                    putNullable("matrixCoefficients", f.matrixCoefficients)
                                    putNullable("variableSize", f.variableSize)
                                    putNullable("packetLength", f.packetLength)
                                    putNullable("dataOffset", f.dataOffset)
                                    putNullable("strideLength", f.strideLength)
                                    putJsonArray("frames") {
                                        f.frames.forEach { fr ->
                                            add(buildJsonObject {
                                                put("frameIndex", fr.frameIndex)
                                                put("width", fr.width)
                                                put("height", fr.height)
                                                put("minBitrateBps", fr.minBitrateBps)
                                                put("maxBitrateBps", fr.maxBitrateBps)
                                                put("maxFrameBytes", fr.maxFrameBytes)
                                                put("defaultInterval100ns", fr.defaultInterval100ns)
                                                put("continuous", fr.continuous)
                                                putJsonArray("fpsList") {
                                                    fr.fpsList.forEach { add(JsonPrimitive(it)) }
                                                }
                                                putNullable("minFps", fr.minFps)
                                                putNullable("maxFps", fr.maxFps)
                                                putNullable("defaultFps", fr.defaultFps)
                                                put("stillImage", fr.stillImage)
                                                put("fixedFrameRate", fr.fixedFrameRate)
                                            })
                                        }
                                    }
                                })
                            }
                        }
                    })
                }
            }
            putJsonArray("cameraControls") {
                report.cameraControls.forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("processingControls") {
                report.processingControls.forEach { add(JsonPrimitive(it)) }
            }
            put("feasibility", report.feasibility)
            put("feasibilityNote", report.feasibilityNote)
            putJsonArray("warnings") {
                report.warnings.forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("limits") {
                UvcDescriptor.LIMITS.forEach { add(JsonPrimitive(it)) }
            }
            put("note", "只读探测：未 claim 接口、未发送 UVC 类控制请求、未取流；等时端点设备在 Android 上无法取流")
        }.toString()
    }

    /* ------------------------------ helpers ----------------------------- */

    private fun hexVid(v: Int): String = String.format(Locale.ROOT, "0x%04x", v and 0xFFFF)

    private fun JsonObjectBuilder.putNullable(key: String, value: String?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Int?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Double?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Long?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}
