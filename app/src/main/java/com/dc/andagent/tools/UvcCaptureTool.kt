package com.dc.andagent.tools

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import com.dc.andagent.bridge.PermissionBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.io.File
import java.io.FileOutputStream
import java.util.Date
import java.util.Locale

/**
 * R173：USB 外接 UVC 摄像头 bulk 取流拍照（MJPEG）。
 *
 * 只支持带 bulk IN 端点的视频流接口（等时端点设备在 Android 上无传输 API，会显式报错）。
 * 除标准 GET_DESCRIPTOR（读配置描述符）与 SET_INTERFACE（切换 alternate setting）外，
 * 只发 UVC 类控制请求（VS_PROBE_CONTROL / VS_COMMIT_CONTROL 的 GET_CUR/SET_CUR）与 bulk IN 读，
 * 不改摄像头其它参数；照片保存到相册 Pictures/AndAgentUvc。
 */
class UvcCaptureTool(
    private val context: Context,
    private val permissions: PermissionBroker,
) : Tool {
    override val name = "usb_uvc_capture"
    override val description = "从 USB 外接 UVC 摄像头采集 MJPEG 照片并保存到系统相册（Pictures/AndAgentUvc）。仅支持带 bulk IN 端点的视频流接口（先用 usb_uvc_probe 确认 feasibility=bulk_capture_possible；等时端点设备在 Android 上无传输 API，会显式报错；协商后 dwMaxPayloadTransferSize 须在 512..16384 字节，否则提交前显式拒绝）。流程：先 otg_request(permission=usb) 授权 → 读取配置描述符选中视频流接口与 bulk IN 端点 → 向视频流接口发 UVC 类控制请求 VS_PROBE_CONTROL（GET_CUR 读当前值 → SET_CUR 指定格式/帧/帧间隔 → GET_CUR 读回协商结果）与 VS_COMMIT_CONTROL（SET_CUR 提交）→ claim 流接口 alternate setting 后按 bulk IN 读取 UVC 载荷包，按载荷头 bHeaderLength/bmHeaderInfo 的 FID 切换与 EOF 标记重组完整帧（带 ERR 位、载荷头损坏、超帧上限或未收 EOF 的残帧丢弃并计数）→ 逐帧校验 JPEG SOI/EOI 后写入相册，返回每帧 uri/displayName/sizeBytes。默认采 1 帧（frames 1-10），format_index 省略时选第一个 MJPEG 格式，frame_index 省略时选该格式最大分辨率帧；仅支持 MJPEG（formatType 0x06），其它格式显式报错不转码；不改摄像头其它参数；finally 释放接口、切回 alternate setting 0 并关闭设备。除标准 GET_DESCRIPTOR 与 SET_INTERFACE 外只发 UVC 类 VS probe/commit 控制请求与 bulk IN 读，不联网；结果反映本次采集，不保证帧率/画质/兼容性。"
    override val parameters = schemaOf(
        "device_id" to intParam("usb_uvc_probe(action=list) 返回的 deviceId；与 vid_pid 二选一，均省略时要求只有唯一 UVC 设备"),
        "vid_pid" to strParam("USB 设备 VID:PID（4 位十六进制冒号分隔，如 046d:0825）；多台同型号时改用 device_id"),
        "format_index" to intParam("可选：视频流接口描述符里的格式索引（MJPEG 格式，省略时选第一个 MJPEG 格式）"),
        "frame_index" to intParam("可选：该格式里的帧索引（省略时选最大分辨率帧）"),
        "frames" to intParam("可选：要保存的照片张数 1-10，默认 1"),
        "timeout_ms" to intParam("可选：本次采集的总超时毫秒数 1000-30000，默认 8000"),
    )
    override val destructive = false

    private data class SavedFrame(
        val index: Int,
        val uri: String,
        val displayName: String,
        val sizeBytes: Int,
    )

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        runCatching {
            val parsed = UvcCaptureRules.parseArgs(args)
            if (parsed.error != null) {
                "ERROR: ${parsed.error}"
            } else {
                capture(parsed)
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun capture(parsed: UvcCaptureArgs): String {
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + parsed.timeoutMs.toLong()
        fun budgetLeft(): Long = deadline - SystemClock.elapsedRealtime()
        fun budgetExpiredError(): String =
            "ERROR: 超时（${parsed.timeoutMs}ms 预算已用完，未完成协商/取流）"
        fun controlTimeout(capMs: Int): Int =
            minOf(capMs.toLong(), budgetLeft().coerceAtLeast(1L)).toInt().coerceAtLeast(1)
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return "ERROR: USB 服务不可用"
        val devices = runCatching { manager.deviceList.values.toList() }.getOrDefault(emptyList())
        val uvcDevices = devices.filter { device ->
            deviceInterfaces(device).any { it.interfaceClass == 0x0E }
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
        // Android 10+ 写 MediaStore 自己的贡献不需要存储权限；旧系统先申请并检查结果。
        if (Build.VERSION.SDK_INT < 29) {
            if (!permissions.ensure(listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))) {
                return "ERROR: 需要存储权限（WRITE_EXTERNAL_STORAGE）才能把照片保存到相册"
            }
        }
        val conn = manager.openDevice(device)
            ?: return "ERROR: 打开 USB 设备失败（可能被系统驱动占用）"

        var claimedIface: UsbInterface? = null
        var alt0Iface: UsbInterface? = null
        try {
            if (budgetLeft() <= 0) return budgetExpiredError()
            val head = ByteArray(9)
            val n = conn.controlTransfer(0x80, 0x06, 0x0200, 0, head, 9, controlTimeout(1500))
            if (n < 9) {
                return if (budgetLeft() <= 0) budgetExpiredError() else "ERROR: 读取配置描述符失败（返回 $n 字节）"
            }
            val total = (head[2].toInt() and 0xFF) or ((head[3].toInt() and 0xFF) shl 8)
            if (total > 16384) {
                return "ERROR: 配置描述符过长（$total 字节，超过 16384 上限）"
            }
            if (total < 9) {
                return "ERROR: 配置描述符长度非法（$total 字节）"
            }
            if (budgetLeft() <= 0) return budgetExpiredError()
            val buf = ByteArray(total)
            val got = conn.controlTransfer(0x80, 0x06, 0x0200, 0, buf, total, controlTimeout(1500))
            if (got < total) {
                return if (budgetLeft() <= 0) budgetExpiredError() else "ERROR: 读取配置描述符不完整（$got/$total 字节）"
            }
            val parsedBuf = UvcDescriptor.parse(buf)
            if (!parsedBuf.ok || parsedBuf.report == null) {
                return "ERROR: 解析配置描述符失败：${parsedBuf.error}"
            }
            val report = parsedBuf.report

            val streamPick = UvcCaptureRules.pickStreamingTarget(report)
            if (streamPick.error != null) return "ERROR: ${streamPick.error}"
            val streaming = streamPick.streaming
                ?: return "ERROR: 未在配置描述符中找到视频流接口的 bulk IN 端点（等时端点设备在 Android 上无法取流；先用 usb_uvc_probe 查看 feasibility）"
            val targetAlt = streamPick.altSetting ?: streaming.altSetting

            val formatPick = UvcCaptureRules.pickFormat(streaming, parsed.formatIndex)
            if (formatPick.error != null) return "ERROR: ${formatPick.error}"
            val format = formatPick.format
                ?: return "ERROR: 该摄像头没有 MJPEG 格式（formatType 0x06），本工具不转码其它格式"
            val framePick = UvcCaptureRules.pickFrame(format, parsed.frameIndex)
            if (framePick.error != null) return "ERROR: ${framePick.error}"
            val frame = framePick.frame ?: return "ERROR: 格式 ${format.formatIndex} 没有可用帧"
            val interval100ns = UvcCaptureRules.frameInterval100ns(frame)

            val ifaceNumber = streaming.interfaceNumber
            val controlSize = UvcCaptureRules.STREAMING_CONTROL_SIZE

            // ① GET_CUR VS_PROBE_CONTROL：读取设备当前 34 字节协商结构。
            if (budgetLeft() <= 0) return budgetExpiredError()
            val probeBuf = ByteArray(controlSize)
            val nProbe = conn.controlTransfer(
                UvcCaptureRules.BM_REQUEST_TYPE_GET,
                UvcCaptureRules.B_REQUEST_GET_CUR,
                UvcCaptureRules.VS_PROBE_CONTROL shl 8,
                ifaceNumber,
                probeBuf,
                controlSize,
                controlTimeout(1500),
            )
            if (nProbe != controlSize) {
                return "ERROR: 读取 VS_PROBE_CONTROL 失败（controlTransfer 返回 $nProbe）"
            }
            val baseCtrl = UvcCaptureRules.parseStreamingControl(probeBuf)
                ?: return "ERROR: 读取 VS_PROBE_CONTROL 失败（controlTransfer 返回 $nProbe）"

            // ② 只改 bmHint/bFormatIndex/bFrameIndex/dwFrameInterval 并清零版本字段后 SET_CUR VS_PROBE_CONTROL。
            val requestedCtrl = UvcCaptureRules.prepareProbe(
                baseCtrl,
                format.formatIndex,
                frame.frameIndex,
                interval100ns,
            )
            val requestedBytes = UvcCaptureRules.encodeStreamingControl(requestedCtrl)
            if (budgetLeft() <= 0) return budgetExpiredError()
            val nSetProbe = conn.controlTransfer(
                UvcCaptureRules.BM_REQUEST_TYPE_SET,
                UvcCaptureRules.B_REQUEST_SET_CUR,
                UvcCaptureRules.VS_PROBE_CONTROL shl 8,
                ifaceNumber,
                requestedBytes,
                controlSize,
                controlTimeout(1500),
            )
            if (nSetProbe != controlSize) {
                return "ERROR: 设置 VS_PROBE_CONTROL 失败（controlTransfer 返回 $nSetProbe）"
            }

            // ③ GET_CUR VS_PROBE_CONTROL：读回协商结果并校验格式/帧未被设备改写。
            if (budgetLeft() <= 0) return budgetExpiredError()
            val readbackBuf = ByteArray(controlSize)
            val nReadback = conn.controlTransfer(
                UvcCaptureRules.BM_REQUEST_TYPE_GET,
                UvcCaptureRules.B_REQUEST_GET_CUR,
                UvcCaptureRules.VS_PROBE_CONTROL shl 8,
                ifaceNumber,
                readbackBuf,
                controlSize,
                controlTimeout(1500),
            )
            if (nReadback != controlSize) {
                return "ERROR: 读取协商结果失败（controlTransfer 返回 $nReadback）"
            }
            val negotiated = UvcCaptureRules.parseStreamingControl(readbackBuf)
                ?: return "ERROR: 读取协商结果失败（controlTransfer 返回 $nReadback）"
            val negErr = UvcCaptureRules.negotiationError(
                format.formatIndex,
                frame.frameIndex,
                negotiated,
            )
            if (negErr != null) return "ERROR: $negErr"
            UvcCaptureRules.payloadSizeError(negotiated)?.let { return "ERROR: $it" }

            // ④ SET_CUR VS_COMMIT_CONTROL：提交协商结果。
            if (budgetLeft() <= 0) return budgetExpiredError()
            val commitBytes = UvcCaptureRules.encodeStreamingControl(negotiated)
            val nCommit = conn.controlTransfer(
                UvcCaptureRules.BM_REQUEST_TYPE_SET,
                UvcCaptureRules.B_REQUEST_SET_CUR,
                UvcCaptureRules.VS_COMMIT_CONTROL shl 8,
                ifaceNumber,
                commitBytes,
                controlSize,
                controlTimeout(1500),
            )
            if (nCommit != controlSize) {
                return "ERROR: 提交 VS_COMMIT_CONTROL 失败（controlTransfer 返回 $nCommit）"
            }

            // ⑤ 找到持有 bulk IN 端点的 streaming alternate setting，claim 并切换。
            val streamIface = findInterface(device, ifaceNumber, targetAlt)
                ?: return "ERROR: 未找到流接口的 bulk IN 端点"
            val endpoint = findBulkInEndpoint(streamIface, streamPick.endpointAddress)
                ?: return "ERROR: 未找到流接口的 bulk IN 端点"
            alt0Iface = findInterface(device, ifaceNumber, 0)
            claimedIface = streamIface
            if (!conn.claimInterface(streamIface, true)) {
                return "ERROR: 占用视频流接口失败（接口 $ifaceNumber alternate setting $targetAlt）"
            }
            if (!conn.setInterface(streamIface)) {
                return "ERROR: 切换视频流接口到 alternate setting $targetAlt 失败"
            }

            // ⑥ bulk IN 读流并按 UVC 载荷头重组完整帧；只把通过 JPEG SOI/EOI 校验的帧计入完成数。
            val readBuf = ByteArray(UvcCaptureRules.bulkBufferSize(negotiated.dwMaxPayloadTransferSize))
            val assembler = UvcFrameAssembler()
            val completedFrames = ArrayList<ByteArray>()
            var packetsRead = 0
            var bytesRead = 0L
            var bulkErrorCount = 0
            var consecutiveBulkErrors = 0
            var stoppedOnConsecutiveErrors = false
            var jpegDropped = 0

            while (completedFrames.size < parsed.frames) {
                val elapsedNow = SystemClock.elapsedRealtime() - startedAt
                if (elapsedNow >= parsed.timeoutMs) break
                val remaining = (parsed.timeoutMs - elapsedNow).coerceAtLeast(1L)
                val sliceTimeoutMs = minOf(remaining, 1000L).toInt().coerceAtLeast(1)
                val read = conn.bulkTransfer(endpoint, readBuf, readBuf.size, sliceTimeoutMs)
                if (read < 0) {
                    bulkErrorCount++
                    consecutiveBulkErrors++
                    if (consecutiveBulkErrors >= 5) {
                        stoppedOnConsecutiveErrors = true
                        break
                    }
                    continue
                }
                consecutiveBulkErrors = 0
                packetsRead++
                bytesRead += read.toLong()
                val frameBytes = assembler.feed(readBuf.copyOfRange(0, read))
                if (frameBytes != null) {
                    if (UvcCaptureRules.isCompleteJpeg(frameBytes)) {
                        completedFrames.add(frameBytes)
                    } else {
                        jpegDropped++
                    }
                }
            }
            assembler.finish()

            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            if (completedFrames.isEmpty()) {
                if (jpegDropped > 0) {
                    return "ERROR: 未获得可用帧（${elapsedMs}ms 内收到 ${jpegDropped} 帧但都未通过 JPEG SOI/EOI 校验；" +
                        "packetsRead=$packetsRead, bytesRead=$bytesRead）"
                }
                if (stoppedOnConsecutiveErrors) {
                    return "ERROR: 连续 5 次 bulkTransfer 返回错误/超时，采集提前结束（未收到完整帧；" +
                        "packetsRead=$packetsRead, bytesRead=$bytesRead, elapsedMs=$elapsedMs）"
                }
                return "ERROR: 采集超时（${elapsedMs}ms 内未收到完整帧；packetsRead=$packetsRead, bytesRead=$bytesRead）"
            }

            // ⑦ 已校验的完整帧写入相册。
            val saved = ArrayList<SavedFrame>()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
            for (frameBytes in completedFrames) {
                val index = saved.size + 1
                val displayName = "uvc_${stamp}_${index}.jpg"
                val uri = try {
                    saveJpeg(frameBytes, displayName)
                } catch (e: SecurityException) {
                    return "ERROR: 写入相册被系统拒绝（需存储权限）：${e.message ?: e.javaClass.simpleName}"
                }
                saved.add(SavedFrame(index, uri, displayName, frameBytes.size))
            }

            val framesDropped = assembler.framesDropped + jpegDropped
            val notes = ArrayList<String>()
            if (saved.size < parsed.frames) {
                notes.add("请求 ${parsed.frames} 帧，实际保存 ${saved.size} 帧")
            }
            if (stoppedOnConsecutiveErrors) {
                notes.add("连续 5 次 bulkTransfer 返回错误/超时，提前结束采集")
            }
            if (bulkErrorCount > 0) {
                notes.add("bulkTransfer 超时/错误 $bulkErrorCount 次")
            }
            if (jpegDropped > 0) {
                notes.add("丢弃 $jpegDropped 帧未通过 JPEG SOI/EOI 校验的数据")
            }
            if (assembler.framesDropped > 0) {
                notes.add("丢弃 ${assembler.framesDropped} 帧带 ERR 位、载荷头损坏或超过 8MB 上限的帧")
            }
            if (assembler.framesTruncated > 0) {
                notes.add("丢弃 ${assembler.framesTruncated} 帧未收到 EOF 的残帧")
            }
            val note = if (notes.isEmpty()) "采集完成" else notes.joinToString("；")

            val product = runCatching { device.productName }.getOrNull() ?: ""
            return buildJsonObject {
                put("status", "OK")
                put("deviceId", runCatching { device.deviceId }.getOrDefault(0))
                put("vid", hexVid(runCatching { device.vendorId }.getOrDefault(0)))
                put("pid", hexVid(runCatching { device.productId }.getOrDefault(0)))
                put("product", product)
                put("interfaceNumber", ifaceNumber)
                put("altSetting", targetAlt)
                put("endpointAddress", String.format(Locale.ROOT, "0x%02X", endpoint.address and 0xFF))
                put("formatIndex", format.formatIndex)
                put("formatName", format.formatName)
                put("frameIndex", frame.frameIndex)
                put("width", frame.width)
                put("height", frame.height)
                put("frameInterval100ns", negotiated.dwFrameInterval)
                put("framesRequested", parsed.frames)
                put("framesCaptured", completedFrames.size)
                put("framesDropped", framesDropped)
                put("framesTruncated", assembler.framesTruncated)
                put("packetsRead", packetsRead)
                put("packetsInvalid", assembler.packetsInvalid)
                put("bytesRead", bytesRead)
                put("elapsedMs", elapsedMs)
                putJsonArray("saved") {
                    saved.forEach { s ->
                        add(buildJsonObject {
                            put("index", s.index)
                            put("uri", s.uri)
                            put("displayName", s.displayName)
                            put("sizeBytes", s.sizeBytes)
                        })
                    }
                }
                putJsonArray("limits") {
                    UvcCaptureRules.LIMITS.forEach { add(JsonPrimitive(it)) }
                }
                put("note", note)
            }.toString()
        } finally {
            // 收尾尽力而为：失败不影响结果，也不单独上报；不改设备其它设置。
            runCatching { alt0Iface?.let { conn.setInterface(it) } }
            runCatching { claimedIface?.let { conn.releaseInterface(it) } }
            runCatching { conn.close() }
        }
    }

    /* ------------------------------ helpers ----------------------------- */

    @Suppress("DEPRECATION")
    private fun deviceInterfaces(device: UsbDevice): List<UsbInterface> {
        val out = ArrayList<UsbInterface>()
        val count = runCatching { device.interfaceCount }.getOrDefault(0)
        for (i in 0 until count) {
            val iface = runCatching { device.getInterface(i) }.getOrNull() ?: continue
            out.add(iface)
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun findInterface(device: UsbDevice, number: Int, altSetting: Int): UsbInterface? {
        val count = runCatching { device.interfaceCount }.getOrDefault(0)
        for (i in 0 until count) {
            val iface = runCatching { device.getInterface(i) }.getOrNull() ?: continue
            if (iface.id == number && iface.alternateSetting == altSetting) return iface
        }
        return null
    }

    private fun findBulkInEndpoint(iface: UsbInterface, expectedAddress: Int?): UsbEndpoint? {
        val count = runCatching { iface.endpointCount }.getOrDefault(0)
        for (i in 0 until count) {
            val ep = runCatching { iface.getEndpoint(i) }.getOrNull() ?: continue
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_IN &&
                (expectedAddress == null || ep.address == expectedAddress)
            ) {
                return ep
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun saveJpeg(bytes: ByteArray, displayName: String): String {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/AndAgentUvc",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore 插入失败")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("无法写入图片数据")
                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                if (resolver.update(uri, publishValues, null, null) <= 0) {
                    throw IllegalStateException("发布图片失败")
                }
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            return uri.toString()
        }

        // API 26-28：写入公共 Pictures/AndAgentUvc 并用 DATA 列登记到 MediaStore。
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "AndAgentUvc",
        )
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("创建相册目录失败：${dir.absolutePath}")
        }
        var outFile = File(dir, displayName)
        if (outFile.exists()) {
            val dot = displayName.lastIndexOf('.')
            val base = if (dot > 0) displayName.substring(0, dot) else displayName
            val ext = if (dot > 0) displayName.substring(dot) else ""
            var suffix = 1
            while (outFile.exists()) {
                outFile = File(dir, "${base}_${suffix}${ext}")
                suffix++
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, outFile.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATA, outFile.absolutePath)
        }
        var uri: Uri? = null
        try {
            FileOutputStream(outFile).use { it.write(bytes) }
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore 插入失败")
        } catch (e: Throwable) {
            runCatching { uri?.let { resolver.delete(it, null, null) } }
            runCatching { outFile.delete() }
            throw e
        }
        val savedUri = uri ?: throw IllegalStateException("MediaStore 插入失败")
        return savedUri.toString()
    }

    private fun hexVid(v: Int): String = String.format(Locale.ROOT, "0x%04x", v and 0xFFFF)
}
