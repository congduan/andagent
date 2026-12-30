package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.roundToLong

/**
 * R173：USB UVC 摄像头 bulk 取流拍照的纯 JVM 规则层（不依赖 Android，不依赖 Tool）。
 *
 * 包含：参数校验、流接口/格式/帧选择、UVC VS probe/commit 34 字节控制结构的编解码、
 * bulk 载荷重组器与 JPEG 完整性校验。协议常量按 UVC 1.1 规范。
 */

data class UvcCaptureArgs(
    val deviceId: Int?,
    val vidPid: String?,
    val formatIndex: Int?,
    val frameIndex: Int?,
    val frames: Int,
    val timeoutMs: Int,
    val error: String?,
)

data class UvcStreamingPick(
    val streaming: UvcStreamingInfo?,
    /** 真正持有 bulk IN 端点的 alternate setting（VS 类特定描述符可在 alt 0；规范中 bulk 视频流接口通常只用 alt 0，非标准设备可能放在其它 alt）。 */
    val altSetting: Int?,
    val endpointAddress: Int?,
    val error: String?,
)

data class UvcFormatPick(val format: UvcFormat?, val error: String?)

data class UvcFramePick(val frame: UvcFrame?, val error: String?)

/**
 * UVC 1.1 Table 4-47：struct uvc_streaming_control，共 34 字节，小端。
 */
data class UvcStreamingControl(
    val bmHint: Int,
    val bFormatIndex: Int,
    val bFrameIndex: Int,
    val dwFrameInterval: Long,
    val wKeyFrameRate: Int,
    val wPFrameRate: Int,
    val wCompQuality: Int,
    val wCompWindowSize: Int,
    val wDelay: Int,
    val dwMaxVideoFrameSize: Long,
    val dwMaxPayloadTransferSize: Long,
    val dwClockFrequency: Long,
    val bmFramingInfo: Int,
    val bPreferredVersion: Int,
    val bMinVersion: Int,
    val bMaxVersion: Int,
)

object UvcCaptureRules {
    const val STREAMING_CONTROL_SIZE = 34

    const val BM_REQUEST_TYPE_SET = 0x21 // host -> device | class | interface
    const val BM_REQUEST_TYPE_GET = 0xA1 // device -> host | class | interface
    const val B_REQUEST_SET_CUR = 0x01
    const val B_REQUEST_GET_CUR = 0x81
    const val VS_PROBE_CONTROL = 0x01
    const val VS_COMMIT_CONTROL = 0x02
    const val CONTROL_TIMEOUT_MS = 1500

    const val FORMAT_TYPE_MJPEG = 0x06
    const val BM_HINT_FRAME_INTERVAL = 0x0001
    const val DEFAULT_FRAME_INTERVAL_100NS = 333333L
    const val DEFAULT_MAX_FRAME_BYTES = 8 * 1024 * 1024
    const val DEFAULT_MAX_PAYLOAD_TRANSFER_SIZE = 16384L
    const val MIN_BULK_BUFFER = 512
    const val MAX_BULK_BUFFER = 16384

    private val VID_PID_REGEX = Regex("^[0-9a-fA-F]{4}:[0-9a-fA-F]{4}$")

    /* ------------------------------ parseArgs ---------------------------- */

    private fun readInt(raw: JsonElement?, typeError: String): Pair<Int?, String?> {
        if (raw == null || raw is JsonNull) return Pair(null, null)
        val p = raw as? JsonPrimitive
        if (p == null || p.isString) return Pair(null, typeError)
        val v = p.content.toIntOrNull() ?: return Pair(null, typeError)
        return Pair(v, null)
    }

    fun parseArgs(args: JsonObject): UvcCaptureArgs {
        fun fail(msg: String) = UvcCaptureArgs(null, null, null, null, 1, 8000, msg)

        val deviceRaw = args["device_id"]
        val (deviceIdRaw, deviceErr) = readInt(deviceRaw, "device_id 必须为整数")
        if (deviceErr != null) return fail(deviceErr)
        if (deviceIdRaw != null && deviceIdRaw <= 0) return fail("device_id 必须为正整数")

        var vidPid: String? = null
        val vidRaw = args["vid_pid"]
        if (vidRaw != null && vidRaw !is JsonNull) {
            val p = vidRaw as? JsonPrimitive
            if (p == null || !p.isString) return fail("vid_pid 必须为字符串")
            val trimmed = p.content.trim()
            if (!VID_PID_REGEX.matches(trimmed)) {
                return fail("vid_pid 格式应为 xxxx:yyyy（4 位十六进制冒号分隔，如 046d:0825）")
            }
            vidPid = trimmed.lowercase(Locale.ROOT)
        }

        if (deviceIdRaw != null && vidPid != null) {
            return fail("device_id 与 vid_pid 只能二选一")
        }

        val (formatRaw, formatErr) = readInt(args["format_index"], "format_index 必须为整数")
        if (formatErr != null) return fail(formatErr)
        if (formatRaw != null && formatRaw <= 0) return fail("format_index 必须为正整数")

        val (frameRaw, frameErr) = readInt(args["frame_index"], "frame_index 必须为整数")
        if (frameErr != null) return fail(frameErr)
        if (frameRaw != null && frameRaw <= 0) return fail("frame_index 必须为正整数")

        val (framesRaw, framesErr) = readInt(args["frames"], "frames 必须为整数")
        if (framesErr != null) return fail(framesErr)
        val frames = framesRaw ?: 1
        if (frames < 1 || frames > 10) return fail("frames 需为 1-10 的整数")

        val (timeoutRaw, timeoutErr) = readInt(args["timeout_ms"], "timeout_ms 必须为整数")
        if (timeoutErr != null) return fail(timeoutErr)
        val timeoutMs = timeoutRaw ?: 8000
        if (timeoutMs < 1000 || timeoutMs > 30000) {
            return fail("timeout_ms 需为 1000-30000 的整数")
        }

        return UvcCaptureArgs(
            deviceId = deviceIdRaw,
            vidPid = vidPid,
            formatIndex = formatRaw,
            frameIndex = frameRaw,
            frames = frames,
            timeoutMs = timeoutMs,
            error = null,
        )
    }

    /* --------------------------- streaming/format ------------------------ */

    private fun parseEndpointAddress(addr: String): Int? {
        val t = addr.trim()
        if (t.isEmpty()) return null
        return if (t.startsWith("0x", ignoreCase = true)) {
            t.substring(2).toIntOrNull(16)
        } else {
            t.toIntOrNull(16)
        }
    }

    /**
     * 在 report.streaming 中找第一个关联了可用 bulk IN 端点的条目，并从 report.interfaces
     * 解析连接着该端点的 alternate setting（`UvcStreamingInfo.altSetting` 是 VS 类特定描述符
     * 所在接口的 alt；规范中 bulk 视频流接口本身通常只用 alt 0，非标准设备可能放在其它 alt）。
     */
    fun pickStreamingTarget(report: UvcReport): UvcStreamingPick {
        for (s in report.streaming) {
            val sameNumber = report.interfaces.filter { it.number == s.interfaceNumber }
            val vsIfaces = sameNumber.filter {
                it.interfaceClass == 0x0E && it.interfaceSubclass == 0x02
            }
            val candidates = if (vsIfaces.isNotEmpty()) vsIfaces else sameNumber
            val addr = parseEndpointAddress(s.endpointAddress)
            if (addr != null) {
                val hit = candidates.firstOrNull { iface ->
                    iface.endpoints.any {
                        it.address == addr && it.directionIn && it.transferType == 2
                    }
                }
                if (hit != null) {
                    return UvcStreamingPick(s, hit.altSetting, addr, null)
                }
            } else {
                val hit = candidates.firstOrNull { iface ->
                    iface.endpoints.any { it.directionIn && it.transferType == 2 }
                }
                if (hit != null) {
                    val ep = hit.endpoints.first { it.directionIn && it.transferType == 2 }
                    return UvcStreamingPick(s, hit.altSetting, ep.address, null)
                }
            }
            // 兜底：streaming 元数据已明确标注 bulk 且地址为 IN，但 interfaces 里找不到对应端点描述。
            if (s.endpointTransferType == "bulk" && addr != null && (addr and 0x80) != 0) {
                val alt = candidates.firstOrNull { iface ->
                    iface.endpoints.any { it.address == addr }
                }?.altSetting ?: s.altSetting
                return UvcStreamingPick(s, alt, addr, null)
            }
        }
        return UvcStreamingPick(
            null,
            null,
            null,
            "未在配置描述符中找到视频流接口的 bulk IN 端点（等时端点设备在 Android 上无法取流；先用 usb_uvc_probe 查看 feasibility）",
        )
    }

    fun pickFormat(streaming: UvcStreamingInfo, formatIndex: Int?): UvcFormatPick {
        if (formatIndex != null) {
            val f = streaming.formats.firstOrNull { it.formatIndex == formatIndex }
                ?: return UvcFormatPick(null, "未找到 format_index=$formatIndex 的格式")
            if (f.formatType != FORMAT_TYPE_MJPEG) {
                return UvcFormatPick(
                    null,
                    "所选格式为 ${f.formatName}，仅支持 MJPEG（formatType 0x06）；请用 format_index 指定 MJPEG 格式",
                )
            }
            return UvcFormatPick(f, null)
        }
        val f = streaming.formats.firstOrNull { it.formatType == FORMAT_TYPE_MJPEG }
            ?: return UvcFormatPick(null, "该摄像头没有 MJPEG 格式（formatType 0x06），本工具不转码其它格式")
        return UvcFormatPick(f, null)
    }

    fun pickFrame(format: UvcFormat, frameIndex: Int?): UvcFramePick {
        if (frameIndex != null) {
            val f = format.frames.firstOrNull { it.frameIndex == frameIndex }
                ?: return UvcFramePick(null, "格式 ${format.formatIndex} 未找到 frame_index=$frameIndex 的帧")
            return UvcFramePick(f, null)
        }
        val best = format.frames
            .sortedWith(
                compareByDescending<UvcFrame> { it.width.toLong() * it.height.toLong() }
                    .thenBy { it.frameIndex },
            )
            .firstOrNull()
            ?: return UvcFramePick(null, "格式 ${format.formatIndex} 没有可用帧")
        return UvcFramePick(best, null)
    }

    fun frameInterval100ns(frame: UvcFrame): Long {
        if (frame.defaultInterval100ns > 0L) return frame.defaultInterval100ns
        val fps = frame.fpsList.firstOrNull { it > 0.0 }
        if (fps != null) {
            val iv = (10_000_000.0 / fps).roundToLong()
            if (iv > 0L) return iv
        }
        return DEFAULT_FRAME_INTERVAL_100NS
    }

    /* ------------------------ streaming control -------------------------- */

    private fun u16(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or
            ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or
            ((b[i + 3].toLong() and 0xFF) shl 24)

    private fun putU16(out: ByteArray, offset: Int, v: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun putU32(out: ByteArray, offset: Int, v: Long) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v shr 8) and 0xFF).toByte()
        out[offset + 2] = ((v shr 16) and 0xFF).toByte()
        out[offset + 3] = ((v shr 24) and 0xFF).toByte()
    }

    fun parseStreamingControl(bytes: ByteArray): UvcStreamingControl? {
        if (bytes.size < STREAMING_CONTROL_SIZE) return null
        return UvcStreamingControl(
            bmHint = u16(bytes, 0),
            bFormatIndex = bytes[2].toInt() and 0xFF,
            bFrameIndex = bytes[3].toInt() and 0xFF,
            dwFrameInterval = u32(bytes, 4),
            wKeyFrameRate = u16(bytes, 8),
            wPFrameRate = u16(bytes, 10),
            wCompQuality = u16(bytes, 12),
            wCompWindowSize = u16(bytes, 14),
            wDelay = u16(bytes, 16),
            dwMaxVideoFrameSize = u32(bytes, 18),
            dwMaxPayloadTransferSize = u32(bytes, 22),
            dwClockFrequency = u32(bytes, 26),
            bmFramingInfo = bytes[30].toInt() and 0xFF,
            bPreferredVersion = bytes[31].toInt() and 0xFF,
            bMinVersion = bytes[32].toInt() and 0xFF,
            bMaxVersion = bytes[33].toInt() and 0xFF,
        )
    }

    fun encodeStreamingControl(ctrl: UvcStreamingControl): ByteArray {
        val out = ByteArray(STREAMING_CONTROL_SIZE)
        putU16(out, 0, ctrl.bmHint)
        out[2] = (ctrl.bFormatIndex and 0xFF).toByte()
        out[3] = (ctrl.bFrameIndex and 0xFF).toByte()
        putU32(out, 4, ctrl.dwFrameInterval)
        putU16(out, 8, ctrl.wKeyFrameRate)
        putU16(out, 10, ctrl.wPFrameRate)
        putU16(out, 12, ctrl.wCompQuality)
        putU16(out, 14, ctrl.wCompWindowSize)
        putU16(out, 16, ctrl.wDelay)
        putU32(out, 18, ctrl.dwMaxVideoFrameSize)
        putU32(out, 22, ctrl.dwMaxPayloadTransferSize)
        putU32(out, 26, ctrl.dwClockFrequency)
        out[30] = (ctrl.bmFramingInfo and 0xFF).toByte()
        out[31] = (ctrl.bPreferredVersion and 0xFF).toByte()
        out[32] = (ctrl.bMinVersion and 0xFF).toByte()
        out[33] = (ctrl.bMaxVersion and 0xFF).toByte()
        return out
    }

    /**
     * 首次 SET_CUR VS_PROBE_CONTROL 前的准备：按 UVC 1.1 Table 4-47，首次 SET 只带
     * bmHint/bFormatIndex/bFrameIndex/dwFrameInterval，`bPreferredVersion`/`bMinVersion`/`bMaxVersion`
     * 必须清零（其余字段沿用 GET_CUR 读到的设备当前值）；commit 时再使用协商回读值。
     */
    fun prepareProbe(
        base: UvcStreamingControl,
        formatIndex: Int,
        frameIndex: Int,
        interval100ns: Long,
    ): UvcStreamingControl = base.copy(
        bmHint = BM_HINT_FRAME_INTERVAL,
        bFormatIndex = formatIndex,
        bFrameIndex = frameIndex,
        dwFrameInterval = interval100ns,
        bPreferredVersion = 0,
        bMinVersion = 0,
        bMaxVersion = 0,
    )

    /**
     * 协商出的 dwMaxPayloadTransferSize 必须落在 [MIN_BULK_BUFFER, MAX_BULK_BUFFER]：
     * Android `bulkTransfer` 单次传输上限 16384 字节，本工具按「一次 bulk 读 = 一个完整 UVC payload」
     * 处理，不做跨读取的分片载荷重组，超出时在 VS_COMMIT 之前显式拒绝（不静默截断）。
     */
    fun payloadSizeError(negotiated: UvcStreamingControl): String? {
        val size = negotiated.dwMaxPayloadTransferSize
        if (size < MIN_BULK_BUFFER.toLong() || size > MAX_BULK_BUFFER.toLong()) {
            return "摄像头协商的 dwMaxPayloadTransferSize=$size 不在 $MIN_BULK_BUFFER..$MAX_BULK_BUFFER 字节范围" +
                "（Android bulkTransfer 单次上限 $MAX_BULK_BUFFER，不做跨读取载荷分片重组）；" +
                "请用 usb_uvc_probe 选择更低分辨率/码率的帧"
        }
        return null
    }

    fun negotiationError(
        requestFormatIndex: Int,
        requestFrameIndex: Int,
        negotiated: UvcStreamingControl,
    ): String? {
        if (negotiated.bFormatIndex == requestFormatIndex &&
            negotiated.bFrameIndex == requestFrameIndex
        ) {
            return null
        }
        return "摄像头协商后格式/帧与请求不一致（请求 format=$requestFormatIndex frame=$requestFrameIndex，" +
            "协商 format=${negotiated.bFormatIndex} frame=${negotiated.bFrameIndex}）"
    }

    /**
     * 计算单次 bulkTransfer 的读缓冲大小：在 512..16384 内按协商值取（超出 16384 的部分
     * 已在 VS_COMMIT 之前由 [payloadSizeError] 显式拒绝，不会走到取流阶段）。
     * 因为缓冲 = 协商的 dwMaxPayloadTransferSize（≤16384），按「一次 bulk 读 = 一个完整
     * UVC payload」处理：一个 payload 恰在一次 bulkTransfer 内；短读（返回值 < 缓冲大小）
     * 是设备给出的完整 payload 边界（UVC bulk 语义），当前实现把每次返回都当作一个 payload
     * 送入 [UvcFrameAssembler]，不做跨读取的分片载荷重组。
     */
    fun bulkBufferSize(maxPayloadTransferSize: Long): Int {
        val payload = if (maxPayloadTransferSize <= 0L) {
            DEFAULT_MAX_PAYLOAD_TRANSFER_SIZE
        } else {
            maxPayloadTransferSize.coerceAtMost(MAX_BULK_BUFFER.toLong())
        }
        return maxOf(MIN_BULK_BUFFER, payload.toInt())
    }

    /* --------------------------- payload / JPEG -------------------------- */

    fun isCompleteJpeg(bytes: ByteArray): Boolean {
        var end = bytes.size
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        if (end < 4) return false
        return bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[end - 2] == 0xFF.toByte() &&
            bytes[end - 1] == 0xD9.toByte()
    }

    val LIMITS: List<String> = listOf(
        "仅支持带 bulk IN 端点的 UVC 摄像头；Android UsbDeviceConnection 没有等时（isochronous）传输 API，等时端点设备无法取流（usb_uvc_probe 的 feasibility=isochronous_only）。",
        "仅支持 MJPEG（formatType 0x06）格式；YUY2/YUV 等未压缩格式、H264/VP8 等格式不支持也不转码，会显式报错。",
        "采集依赖设备对 VS_PROBE_CONTROL/VS_COMMIT_CONTROL 的兼容性：控制结构按 UVC 1.1 的 34 字节布局收发，不协商 UVC 1.5 扩展字段；协商出的 dwMaxPayloadTransferSize 必须在 512..16384 字节内（Android bulkTransfer 单次上限 16384，本工具按一次 bulk 读等于一个完整 UVC payload 处理、不做跨读取载荷分片重组），超出会在提交前显式拒绝而不是静默截断；部分设备协商后会改写格式/帧（工具会报错而不是继续取流）或直接拒绝。",
        "不保证帧率、画质、曝光、白平衡、对焦；除标准 GET_DESCRIPTOR（读配置描述符）与 SET_INTERFACE（切换 alternate setting）外，UVC 类请求只发 VS_PROBE_CONTROL/VS_COMMIT_CONTROL 的 GET_CUR/SET_CUR，其余只有 bulk IN 读，不改摄像头其它参数。",
        "单帧超过 8MB 上限、带 ERR 位、载荷头损坏、未收到 EOF 的残帧都会丢弃并计数，不补齐、不重试。",
        "首帧可能包含摄像头在提交前已在输出的旧数据；只保留前 frames 帧通过 JPEG SOI/EOI 校验的完整帧，未通过校验的计入 framesDropped 并继续读下一帧直到超时或满额。",
        "照片保存到相册 Pictures/AndAgentUvc（Android 10+ 无需存储权限，旧系统需存储权限）；采集结束后尽力切回 alternate setting 0 并释放接口，失败不单独上报。",
    )
}

/**
 * UVC payload 头解析与帧重组器（有状态）。
 *
 * 载荷头（UVC 1.1 2.4.3.3）：
 *  - byte0 bHeaderLength：合法头长 = `2 + (带 PTS 的 4) + (带 SCR 的 6)`（SCR-only 最小 8，
 *    PTS-only 最小 6，两者都有 12），且不超过包长
 *  - byte1 bmHeaderInfo：bit0 FID、bit1 EOF、bit2 PTS、bit3 SCR、bit4 RES、bit5 STI、
 *    bit6 ERR、bit7 EOH
 *  - 数据区从 bHeaderLength 开始；PTS/SCR 位于头内，不当作 JPEG 数据。
 *
 * 计数口径：
 *  - packetsInvalid：载荷头非法（长度不在 2..12、超过包长、头长小于按 PTS/SCR 标志算出的
 *    最小头长：SCR-only 8、PTS-only 6、两者都有 12）
 *  - framesCompleted：收到 EOF 且当前帧有效（未置 ERR、未超 maxFrameBytes）
 *  - framesDropped：带 ERR / 超限 / 未通过 JPEG 校验的无效帧（在 EOF、FID 切换或 finish 时丢弃）
 *  - framesTruncated：有效但未收到 EOF 即结束的残帧（FID 切换或 finish）
 *    计数互斥：同一帧只进 dropped 或 truncated 之一（无效优先记 dropped）
 *  - bytesDiscarded：被丢弃的无效包字节、被丢弃/残帧的已缓冲数据字节
 */
class UvcFrameAssembler(
    private val maxFrameBytes: Int = UvcCaptureRules.DEFAULT_MAX_FRAME_BYTES,
) {
    var packetsAccepted: Int = 0
        private set
    var packetsInvalid: Int = 0
        private set
    var framesCompleted: Int = 0
        private set
    var framesDropped: Int = 0
        private set
    var framesTruncated: Int = 0
        private set
    var bytesDiscarded: Long = 0L
        private set

    private var active = false
    private var currentFid = 0
    private var currentInvalid = false
    private val buffer = ByteArrayOutputStream()

    /** 送入一个 bulk 读到的 UVC payload；若该包以 EOF 结束了一个有效帧则返回完整帧字节。 */
    fun feed(packet: ByteArray): ByteArray? {
        if (packet.size < 2) {
            packetsInvalid++
            bytesDiscarded += packet.size.toLong()
            if (active) currentInvalid = true
            return null
        }
        val headerLength = packet[0].toInt() and 0xFF
        if (headerLength < 2 || headerLength > 12 || headerLength > packet.size) {
            packetsInvalid++
            bytesDiscarded += packet.size.toLong()
            // 载荷头损坏时无法定位数据边界：当前帧已缺失中间数据，必须判无效。
            if (active) currentInvalid = true
            return null
        }
        val info = packet[1].toInt() and 0xFF
        val hasPts = (info and 0x04) != 0
        val hasScr = (info and 0x08) != 0
        val minHeader = 2 + (if (hasPts) 4 else 0) + (if (hasScr) 6 else 0)
        if (headerLength < minHeader) {
            packetsInvalid++
            bytesDiscarded += packet.size.toLong()
            if (active) currentInvalid = true
            return null
        }

        packetsAccepted++
        val fid = info and 0x01
        val eof = (info and 0x02) != 0
        val err = (info and 0x40) != 0

        if (!active) {
            active = true
            currentFid = fid
            currentInvalid = false
            buffer.reset()
        } else if (fid != currentFid) {
            // 上一帧未收到 EOF 即被新 FID 截断；计数互斥：无效帧记 dropped，有效残帧记 truncated。
            if (currentInvalid) framesDropped++ else framesTruncated++
            bytesDiscarded += buffer.size().toLong()
            buffer.reset()
            currentFid = fid
            currentInvalid = false
        }

        if (err) currentInvalid = true

        val dataLength = packet.size - headerLength
        if (!currentInvalid) {
            if (buffer.size().toLong() + dataLength.toLong() > maxFrameBytes.toLong()) {
                currentInvalid = true
                bytesDiscarded += buffer.size().toLong() + dataLength.toLong()
                buffer.reset()
            } else {
                buffer.write(packet, headerLength, dataLength)
            }
        } else {
            bytesDiscarded += dataLength.toLong()
        }

        if (eof) {
            var completed: ByteArray? = null
            if (!currentInvalid) {
                framesCompleted++
                completed = buffer.toByteArray()
            } else {
                framesDropped++
                bytesDiscarded += buffer.size().toLong()
            }
            active = false
            currentFid = 0
            currentInvalid = false
            buffer.reset()
            return completed
        }
        return null
    }

    /** 采集结束调用：仍未收 EOF 的当前帧记为残帧（已无效则记丢弃）。 */
    fun finish() {
        if (!active) return
        if (currentInvalid) {
            framesDropped++
        } else {
            framesTruncated++
        }
        bytesDiscarded += buffer.size().toLong()
        active = false
        currentFid = 0
        currentInvalid = false
        buffer.reset()
    }
}
