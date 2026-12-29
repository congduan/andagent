package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import kotlin.math.roundToLong

/**
 * R167：USB UVC 摄像头描述符级只读能力探测（纯 JVM，不依赖 Android，坏输入绝不抛异常）。
 *
 * 解析 USB 2.0 配置描述符字节流（配置头 / 接口 / 端点）以及 UVC 1.0/1.1 类特定
 * CS_INTERFACE 描述符（VC Header / Terminal / Unit，VS Input Header / Format / Frame /
 * Color Matching），并给出取流可行性判定（feasibility）。
 */

data class UvcEndpoint(
    val address: Int,
    val directionIn: Boolean,
    val endpointNumber: Int,
    val transferType: Int,
    val transferTypeName: String,
    val maxPacketSize: Int,
    /** wMaxPacketSize bit12..11 原始编码（0→1 次/微帧、1→2 次、2→3 次、3 保留），当前未输出到 JSON。 */
    val transactionsPerMicroframeCode: Int,
    val interval: Int,
)

data class UvcInterfaceInfo(
    val number: Int,
    val altSetting: Int,
    val endpointCount: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val className: String,
    val endpoints: List<UvcEndpoint>,
)

data class UvcVcHeader(
    val bcdUvc: Int,
    val bcdUvcText: String,
    val totalLength: Int,
    val clockFrequencyHz: Long,
    val interfacesInCollection: List<Int>,
)

// 焦距为设备自定义单位原始值，不保证毫米（UVC 1.5 Appendix D.1）。
data class UvcTerminal(
    val id: Int,
    val kind: String,
    val terminalType: Int,
    val terminalTypeName: String,
    val assocId: Int,
    val sourceId: Int?,
    val focalMin: Int?,
    val focalMax: Int?,
    val ocular: Int?,
    val controlBits: List<String>,
)

data class UvcUnit(
    val id: Int,
    val kind: String,
    val sourceIds: List<Int>,
    val controlBits: List<String>,
    val controlBitIndexes: List<Int>,
    val multiplier: Int?,
    val guid: String?,
    val videoStandards: Int? = null,
)

data class UvcControlInfo(
    val header: UvcVcHeader?,
    val terminals: List<UvcTerminal>,
    val units: List<UvcUnit>,
)

data class UvcFrame(
    val frameIndex: Int,
    val width: Int,
    val height: Int,
    val minBitrateBps: Long,
    val maxBitrateBps: Long,
    val maxFrameBytes: Long,
    val defaultInterval100ns: Long,
    val continuous: Boolean,
    val fpsList: List<Double>,
    val minFps: Double?,
    val maxFps: Double?,
    val defaultFps: Double?,
    val stillImage: Boolean,
    val fixedFrameRate: Boolean,
)

data class UvcFormat(
    val formatIndex: Int,
    val formatType: Int,
    val formatName: String,
    /** 未压缩/frame_based/stream_based 为视频编码格式 GUID；MPEG2TS 为 guidStrideFormat（stride 数据格式 GUID，非视频编码）。 */
    val guid: String?,
    val bitsPerPixel: Int?,
    val colorPrimaries: Int?,
    val frames: List<UvcFrame>,
    val transferCharacteristics: Int? = null,
    val matrixCoefficients: Int? = null,
    val variableSize: Int? = null,
    val packetLength: Long? = null,
    val dataOffset: Int? = null,
    val strideLength: Int? = null,
)

data class UvcStreamingInfo(
    val interfaceNumber: Int,
    val altSetting: Int,
    val endpointAddress: String,
    val endpointTransferType: String,
    val bmInfo: Int,
    val terminalLink: Int,
    val stillCaptureMethod: Int,
    val triggerSupport: Int,
    val triggerUsage: Int,
    val formatCount: Int,
    val formats: List<UvcFormat>,
)

data class UvcReport(
    val numInterfaces: Int,
    val configValue: Int,
    val selfPowered: Boolean,
    val remoteWakeup: Boolean,
    val maxPowerMa: Int,
    val interfaces: List<UvcInterfaceInfo>,
    val control: UvcControlInfo?,
    val streaming: List<UvcStreamingInfo>,
    val warnings: List<String>,
    val feasibility: String,
    val feasibilityNote: String,
    val cameraControls: List<String>,
    val processingControls: List<String>,
)

data class UvcParse(
    val ok: Boolean,
    val error: String?,
    val report: UvcReport?,
)

data class UvcCandidate(val deviceId: Int, val vid: Int, val pid: Int)

data class UvcSelection(val deviceId: Int?, val error: String?)

data class UvcArgs(
    val action: String,
    val deviceId: Int?,
    val vidPid: String?,
    val error: String?,
)

object UvcDescriptor {
    const val MAX_CONFIG_LENGTH = 16384
    private const val DESC_CONFIG = 0x02
    private const val DESC_INTERFACE = 0x04
    private const val DESC_ENDPOINT = 0x05
    private const val DESC_CS_INTERFACE = 0x24

    private val VID_PID_REGEX = Regex("^[0-9a-fA-F]{4}:[0-9a-fA-F]{4}$")

    private class FormatBuilder(
        val formatIndex: Int,
        val formatType: Int,
        val formatName: String,
        val guid: String?,
        val bitsPerPixel: Int?,
    ) {
        var colorPrimaries: Int? = null
        var transferCharacteristics: Int? = null
        var matrixCoefficients: Int? = null
        var variableSize: Int? = null
        var packetLength: Long? = null
        var dataOffset: Int? = null
        var strideLength: Int? = null
        val frames = ArrayList<UvcFrame>()
    }

    private class StreamingBuilder(val interfaceNumber: Int, val altSetting: Int) {
        var formatCount: Int = 0
        var totalLength: Int = 0
        var endpointAddress: String = ""
        var bmInfo: Int = 0
        var terminalLink: Int = 0
        var stillCaptureMethod: Int = 0
        var triggerSupport: Int = 0
        var triggerUsage: Int = 0
        var controlSize: Int = 0
        val formats = ArrayList<FormatBuilder>()
    }

    /* ------------------------------ helpers ----------------------------- */

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    private fun le16(b: ByteArray, i: Int): Int = u8(b, i) or (u8(b, i + 1) shl 8)

    private fun le32(b: ByteArray, i: Int): Long =
        u8(b, i).toLong() or
            (u8(b, i + 1).toLong() shl 8) or
            (u8(b, i + 2).toLong() shl 16) or
            (u8(b, i + 3).toLong() shl 24)

    private fun hex2(v: Int): String = String.format(Locale.ROOT, "%02X", v and 0xFF)

    private fun hex4(v: Int): String = String.format(Locale.ROOT, "%04X", v and 0xFFFF)

    fun round2(v: Double): Double = (v * 100.0).roundToLong() / 100.0

    /* ------------------------------ parse ------------------------------- */

    fun parse(bytes: ByteArray): UvcParse {
        if (bytes.isEmpty()) return UvcParse(false, "empty", null)
        val firstLen = u8(bytes, 0)
        if (firstLen == 0) return UvcParse(false, "zero_length", null)
        if (firstLen < 2) return UvcParse(false, "bad_length", null)
        if (firstLen > bytes.size) return UvcParse(false, "truncated", null)
        val firstType = u8(bytes, 1)
        if (firstType != DESC_CONFIG || firstLen < 9) return UvcParse(false, "bad_config", null)
        val wTotalLength = le16(bytes, 2)
        if (wTotalLength < 9) return UvcParse(false, "bad_config", null)
        if (wTotalLength > MAX_CONFIG_LENGTH) return UvcParse(false, "too_large", null)
        if (wTotalLength > bytes.size) return UvcParse(false, "truncated", null)
        val limit = wTotalLength

        val numInterfaces = u8(bytes, 4)
        val configValue = u8(bytes, 5)
        val bmAttributes = u8(bytes, 7)
        val selfPowered = (bmAttributes and 0x40) != 0
        val remoteWakeup = (bmAttributes and 0x20) != 0
        val maxPowerMa = u8(bytes, 8) * 2

        val warnings = LinkedHashSet<String>()
        val interfaces = ArrayList<UvcInterfaceInfo>()
        var currentInterfaceIndex = -1
        var currentInterface: UvcInterfaceInfo? = null

        var vcHeader: UvcVcHeader? = null
        val terminals = ArrayList<UvcTerminal>()
        val units = ArrayList<UvcUnit>()

        val streamingBuilders = LinkedHashMap<Pair<Int, Int>, StreamingBuilder>()
        var currentFormat: FormatBuilder? = null

        fun warn(msg: String) {
            warnings.add(msg)
        }

        var i = 0
        while (i < limit) {
            val bLength = u8(bytes, i)
            if (bLength == 0) return UvcParse(false, "zero_length", null)
            if (bLength < 2) return UvcParse(false, "bad_length", null)
            if (i + bLength > limit) return UvcParse(false, "truncated", null)
            val d = bytes.copyOfRange(i, i + bLength)
            val type = u8(d, 1)

            when (type) {
                DESC_CONFIG -> {
                    // 配置头已解析；后续重复配置描述符静默忽略。
                }
                DESC_INTERFACE -> {
                    if (bLength < 9) {
                        warn("interface descriptor too short")
                    } else {
                        val cls = u8(d, 5)
                        val info = UvcInterfaceInfo(
                            number = u8(d, 2),
                            altSetting = u8(d, 3),
                            endpointCount = u8(d, 4),
                            interfaceClass = cls,
                            interfaceSubclass = u8(d, 6),
                            interfaceProtocol = u8(d, 7),
                            className = if (cls == 0x0E) "video" else "class_0x${hex2(cls)}",
                            endpoints = emptyList(),
                        )
                        interfaces.add(info)
                        currentInterfaceIndex = interfaces.size - 1
                        currentInterface = info
                        currentFormat = null
                    }
                }
                DESC_ENDPOINT -> {
                    if (bLength < 7) {
                        warn("endpoint descriptor too short")
                    } else if (currentInterfaceIndex >= 0) {
                        val address = u8(d, 2)
                        val attr = u8(d, 3)
                        val transferType = attr and 0x03
                        val wMaxPacket = le16(d, 4)
                        val ep = UvcEndpoint(
                            address = address,
                            directionIn = (address and 0x80) != 0,
                            endpointNumber = address and 0x0F,
                            transferType = transferType,
                            transferTypeName = transferTypeName(transferType),
                            maxPacketSize = wMaxPacket and 0x07FF,
                            transactionsPerMicroframeCode = (wMaxPacket shr 11) and 0x03,
                            interval = u8(d, 6),
                        )
                        val iface = interfaces[currentInterfaceIndex]
                        val updated = iface.copy(endpoints = iface.endpoints + ep)
                        interfaces[currentInterfaceIndex] = updated
                        currentInterface = updated
                    }
                }
                DESC_CS_INTERFACE -> {
                    val iface = currentInterface
                    if (iface != null && iface.interfaceClass == 0x0E && bLength >= 3) {
                        val subtype = u8(d, 2)
                        when (iface.interfaceSubclass) {
                            0x01 -> parseVcDescriptor(
                                subtype = subtype,
                                d = d,
                                len = bLength,
                                warn = ::warn,
                                onHeader = { vcHeader = it },
                                terminals = terminals,
                                units = units,
                            )
                            0x02 -> {
                                val key = iface.number to iface.altSetting
                                val builder = streamingBuilders.getOrPut(key) {
                                    StreamingBuilder(iface.number, iface.altSetting)
                                }
                                currentFormat = parseVsDescriptor(
                                    subtype = subtype,
                                    d = d,
                                    len = bLength,
                                    builder = builder,
                                    currentFormat = currentFormat,
                                    warn = ::warn,
                                )
                            }
                        }
                    }
                }
                else -> {
                    // 字符串（0x03）、IAD（0x0B）、HID（0x21）等其它描述符静默跳过。
                }
            }
            i += bLength
        }

        val streaming = streamingBuilders.values.map { sb ->
            val ep = resolveStreamingEndpoint(sb.endpointAddress, sb.interfaceNumber, interfaces)
            if (ep == null) warn("streaming endpoint not found for interface ${sb.interfaceNumber}")
            UvcStreamingInfo(
                interfaceNumber = sb.interfaceNumber,
                altSetting = sb.altSetting,
                endpointAddress = sb.endpointAddress.ifEmpty { ep?.let { formatAddress(it.address) } ?: "" },
                endpointTransferType = ep?.transferTypeName ?: "unknown",
                bmInfo = sb.bmInfo,
                terminalLink = sb.terminalLink,
                stillCaptureMethod = sb.stillCaptureMethod,
                triggerSupport = sb.triggerSupport,
                triggerUsage = sb.triggerUsage,
                formatCount = sb.formatCount,
                formats = sb.formats.map { fb ->
                    UvcFormat(
                        formatIndex = fb.formatIndex,
                        formatType = fb.formatType,
                        formatName = fb.formatName,
                        guid = fb.guid,
                        bitsPerPixel = fb.bitsPerPixel,
                        colorPrimaries = fb.colorPrimaries,
                        frames = fb.frames.toList(),
                        transferCharacteristics = fb.transferCharacteristics,
                        matrixCoefficients = fb.matrixCoefficients,
                        variableSize = fb.variableSize,
                        packetLength = fb.packetLength,
                        dataOffset = fb.dataOffset,
                        strideLength = fb.strideLength,
                    )
                },
            )
        }

        val control = if (vcHeader != null || terminals.isNotEmpty() || units.isNotEmpty()) {
            UvcControlInfo(vcHeader, terminals.toList(), units.toList())
        } else {
            null
        }

        val cameraControls = LinkedHashSet<String>()
        for (t in terminals) {
            if (t.kind == "camera") cameraControls.addAll(t.controlBits)
        }
        val processingControls = LinkedHashSet<String>()
        for (u in units) {
            if (u.kind == "processing") processingControls.addAll(u.controlBits)
        }

        val feas = feasibility(interfaces)
        val report = UvcReport(
            numInterfaces = numInterfaces,
            configValue = configValue,
            selfPowered = selfPowered,
            remoteWakeup = remoteWakeup,
            maxPowerMa = maxPowerMa,
            interfaces = interfaces.toList(),
            control = control,
            streaming = streaming,
            warnings = warnings.toList(),
            feasibility = feas,
            feasibilityNote = feasibilityNote(feas),
            cameraControls = cameraControls.toList(),
            processingControls = processingControls.toList(),
        )
        return UvcParse(true, null, report)
    }

    private fun resolveStreamingEndpoint(
        headerAddress: String,
        interfaceNumber: Int,
        interfaces: List<UvcInterfaceInfo>,
    ): UvcEndpoint? {
        val candidates = interfaces.filter {
            it.interfaceClass == 0x0E && it.interfaceSubclass == 0x02 && it.number == interfaceNumber
        }
        if (headerAddress.isNotEmpty()) {
            val addr = headerAddress.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: return null
            candidates.forEach { iface ->
                iface.endpoints.firstOrNull { it.address == addr }?.let { return it }
            }
            return null
        }
        candidates.forEach { iface ->
            iface.endpoints.firstOrNull { it.directionIn }?.let { return it }
        }
        return null
    }

    private fun formatAddress(address: Int): String = "0x${hex2(address)}"

    private fun transferTypeName(transferType: Int): String = when (transferType) {
        0 -> "control"
        1 -> "isochronous"
        2 -> "bulk"
        3 -> "interrupt"
        else -> "unknown"
    }

    /* --------------------------- VC descriptors -------------------------- */

    private fun parseVcDescriptor(
        subtype: Int,
        d: ByteArray,
        len: Int,
        warn: (String) -> Unit,
        onHeader: (UvcVcHeader) -> Unit,
        terminals: MutableList<UvcTerminal>,
        units: MutableList<UvcUnit>,
    ) {
        when (subtype) {
            0x01 -> {
                if (len < 12) {
                    warn("VC header too short")
                    return
                }
                val bcd = le16(d, 3)
                val total = le16(d, 5)
                val clock = le32(d, 7)
                val count = u8(d, 11)
                val ifs = ArrayList<Int>()
                val avail = len - 12
                if (12 + count > len) warn("VC header interfaces truncated")
                for (k in 0 until minOf(count, avail)) {
                    ifs.add(u8(d, 12 + k))
                }
                onHeader(
                    UvcVcHeader(
                        bcdUvc = bcd,
                        bcdUvcText = bcdText(bcd),
                        totalLength = total,
                        clockFrequencyHz = clock,
                        interfacesInCollection = ifs,
                    ),
                )
            }
            0x02 -> {
                if (len < 8) {
                    warn("VC input terminal too short")
                    return
                }
                val id = u8(d, 3)
                val terminalType = le16(d, 4)
                val assoc = u8(d, 6)
                val typeName = when (terminalType) {
                    0x0100 -> "usb_vendor_specific"
                    0x0101 -> "usb_streaming"
                    0x0200 -> "input_vendor_specific"
                    0x0201 -> "camera"
                    0x0202 -> "media_transport"
                    else -> "type_0x${hex4(terminalType)}"
                }
                val kind = if (terminalType == 0x0201) "camera" else "input"
                var focalMin: Int? = null
                var focalMax: Int? = null
                var ocular: Int? = null
                var controlBits: List<String> = emptyList()
                if (terminalType == 0x0201) {
                    if (len < 15) {
                        warn("VC camera terminal too short")
                        return
                    }
                    focalMin = le16(d, 8)
                    focalMax = le16(d, 10)
                    ocular = le16(d, 12)
                    val controlSize = u8(d, 14)
                    if (15 + controlSize > len) {
                        warn("VC camera terminal controls truncated")
                    }
                    if (controlSize > 3) {
                        warn("VC camera terminal bmControls larger than 3 bytes; extra bytes ignored")
                    }
                    val bytesAvail = minOf(controlSize, 3, len - 15)
                    var bits = 0L
                    for (k in 0 until bytesAvail) {
                        bits = bits or (u8(d, 15 + k).toLong() shl (8 * k))
                    }
                    controlBits = cameraControlNames(bits)
                }
                terminals.add(
                    UvcTerminal(
                        id = id,
                        kind = kind,
                        terminalType = terminalType,
                        terminalTypeName = typeName,
                        assocId = assoc,
                        sourceId = null,
                        focalMin = focalMin,
                        focalMax = focalMax,
                        ocular = ocular,
                        controlBits = controlBits,
                    ),
                )
            }
            0x03 -> {
                if (len < 9) {
                    warn("VC output terminal too short")
                    return
                }
                val id = u8(d, 3)
                val terminalType = le16(d, 4)
                val assoc = u8(d, 6)
                val source = u8(d, 7)
                val typeName = when (terminalType) {
                    0x0100 -> "usb_vendor_specific"
                    0x0101 -> "usb_streaming"
                    0x0300 -> "output_vendor_specific"
                    0x0301 -> "display"
                    0x0302 -> "media_transport_output"
                    else -> "type_0x${hex4(terminalType)}"
                }
                terminals.add(
                    UvcTerminal(
                        id = id,
                        kind = "output",
                        terminalType = terminalType,
                        terminalTypeName = typeName,
                        assocId = assoc,
                        sourceId = source,
                        focalMin = null,
                        focalMax = null,
                        ocular = null,
                        controlBits = emptyList(),
                    ),
                )
            }
            0x04 -> {
                if (len < 6) {
                    warn("VC selector unit too short")
                    return
                }
                val id = u8(d, 3)
                val n = u8(d, 4)
                if (6 + n > len) {
                    warn("VC selector unit too short")
                    return
                }
                val pins = ArrayList<Int>()
                for (k in 0 until n) {
                    pins.add(u8(d, 5 + k))
                }
                units.add(
                    UvcUnit(
                        id = id,
                        kind = "selector",
                        sourceIds = pins,
                        controlBits = emptyList(),
                        controlBitIndexes = emptyList(),
                        multiplier = null,
                        guid = null,
                    ),
                )
            }
            0x05 -> {
                if (len < 8) {
                    warn("VC processing unit too short")
                    return
                }
                val controlSize = u8(d, 7)
                if (len < 10 + controlSize) {
                    warn("VC processing unit too short")
                    return
                }
                val id = u8(d, 3)
                val source = u8(d, 4)
                val multiplier = le16(d, 5)
                if (controlSize > 3) {
                    warn("VC processing unit bmControls larger than 3 bytes; extra bytes ignored")
                }
                val bytesAvail = minOf(controlSize, 3)
                var bits = 0L
                for (k in 0 until bytesAvail) {
                    bits = bits or (u8(d, 8 + k).toLong() shl (8 * k))
                }
                val vsOffset = 9 + controlSize
                val videoStandards = u8(d, vsOffset)
                units.add(
                    UvcUnit(
                        id = id,
                        kind = "processing",
                        sourceIds = listOf(source),
                        controlBits = processingControlNames(bits),
                        controlBitIndexes = emptyList(),
                        multiplier = multiplier,
                        guid = null,
                        videoStandards = videoStandards,
                    ),
                )
            }
            0x06 -> {
                if (len < 22) {
                    warn("VC extension unit too short")
                    return
                }
                val nPins = u8(d, 21)
                if (len < 23 + nPins) {
                    warn("VC extension unit too short")
                    return
                }
                val controlSizeOffset = 22 + nPins
                val controlSize = u8(d, controlSizeOffset)
                if (len < 24 + nPins + controlSize) {
                    warn("VC extension unit too short")
                    return
                }
                val id = u8(d, 3)
                val guid = guidToString(d, 4)
                val pins = ArrayList<Int>()
                for (k in 0 until nPins) {
                    pins.add(u8(d, 22 + k))
                }
                val indexes = ArrayList<Int>()
                for (k in 0 until controlSize) {
                    val byte = u8(d, controlSizeOffset + 1 + k)
                    for (bit in 0 until 8) {
                        if (((byte shr bit) and 1) == 1) indexes.add(k * 8 + bit)
                    }
                }
                units.add(
                    UvcUnit(
                        id = id,
                        kind = "extension",
                        sourceIds = pins,
                        controlBits = indexes.map { "bit$it" },
                        controlBitIndexes = indexes,
                        multiplier = null,
                        guid = guid,
                    ),
                )
            }
            else -> warn("unknown CS subtype 0x${hex2(subtype)}")
        }
    }

    private fun bcdText(v: Int): String {
        val hi = ((v shr 8) and 0xFF).toString(16).uppercase(Locale.ROOT)
        val lo = (v and 0xFF).toString(16).uppercase(Locale.ROOT).padStart(2, '0')
        return "$hi.$lo"
    }

    /* --------------------------- VS descriptors -------------------------- */

    private fun parseVsDescriptor(
        subtype: Int,
        d: ByteArray,
        len: Int,
        builder: StreamingBuilder,
        currentFormat: FormatBuilder?,
        warn: (String) -> Unit,
    ): FormatBuilder? {
        // UVC 1.5 Table A-6 格式起点子类型：0x13/0x16 为 H264/VP8，0x15/0x18 为其 simulcast 变体；
        // 这些格式不被本解析器支持，但仍要清空 currentFormat，避免后续帧/颜色描述符挂到旧格式上。
        val isFormatStart = subtype == 0x04 || subtype == 0x06 || subtype == 0x0A ||
            subtype == 0x0C || subtype == 0x10 || subtype == 0x12 ||
            subtype == 0x13 || subtype == 0x15 || subtype == 0x16 || subtype == 0x18
        val prev = if (isFormatStart) null else currentFormat
        when (subtype) {
            0x01 -> {
                if (len < 13) {
                    warn("VS input header too short")
                    return prev
                }
                builder.formatCount = u8(d, 3)
                builder.totalLength = le16(d, 4)
                builder.endpointAddress = formatAddress(u8(d, 6))
                builder.bmInfo = u8(d, 7)
                builder.terminalLink = u8(d, 8)
                builder.stillCaptureMethod = u8(d, 9)
                builder.triggerSupport = u8(d, 10)
                builder.triggerUsage = u8(d, 11)
                builder.controlSize = u8(d, 12)
                if (13 + builder.formatCount * builder.controlSize > len) {
                    warn("VS input header controls exceed length")
                }
            }
            0x04 -> {
                if (len < 27) {
                    warn("VS format uncompressed too short")
                    return prev
                }
                val guid = guidToString(d, 5)
                val fb = FormatBuilder(
                    formatIndex = u8(d, 3),
                    formatType = 0x04,
                    formatName = formatNameForGuid(guid ?: ""),
                    guid = guid,
                    bitsPerPixel = u8(d, 21),
                )
                builder.formats.add(fb)
                return fb
            }
            0x06 -> {
                if (len < 11) {
                    warn("VS format mjpeg too short")
                    return prev
                }
                val fb = FormatBuilder(
                    formatIndex = u8(d, 3),
                    formatType = 0x06,
                    formatName = "MJPEG",
                    guid = null,
                    bitsPerPixel = null,
                )
                builder.formats.add(fb)
                return fb
            }
            0x0A -> {
                if (len < 23) {
                    warn("VS format mpeg2ts too short")
                    return prev
                }
                // MPEG-2 TS Payload 1.5 Table 3-1：偏移 7 的 GUID 是 guidStrideFormat
                // （附加 stride 数据格式），不是视频编码格式，不能用来给 formatName 命名。
                val guid = guidToString(d, 7)
                val fb = FormatBuilder(
                    formatIndex = u8(d, 3),
                    formatType = 0x0A,
                    formatName = "MPEG2TS",
                    guid = guid,
                    bitsPerPixel = null,
                )
                fb.dataOffset = u8(d, 4)
                fb.packetLength = u8(d, 5).toLong()
                fb.strideLength = u8(d, 6)
                builder.formats.add(fb)
                return fb
            }
            0x0C -> {
                if (len < 9) {
                    warn("VS format dv too short")
                    return prev
                }
                val fb = FormatBuilder(
                    formatIndex = u8(d, 3),
                    formatType = 0x0C,
                    formatName = "DV",
                    guid = null,
                    bitsPerPixel = null,
                )
                builder.formats.add(fb)
                return fb
            }
            0x0D -> {
                if (len < 6) {
                    warn("VS color matching too short")
                    return prev
                }
                if (prev != null) {
                    prev.colorPrimaries = u8(d, 3)
                    prev.transferCharacteristics = u8(d, 4)
                    prev.matrixCoefficients = u8(d, 5)
                }
            }
            0x10 -> {
                if (len < 28) {
                    warn("VS format frame_based too short")
                    return prev
                }
                val guid = guidToString(d, 5)
                val guidName = formatNameForGuid(guid ?: "")
                val fb = FormatBuilder(
                    formatIndex = u8(d, 3),
                    formatType = 0x10,
                    formatName = if (guidName != "unknown") guidName else "frame_based",
                    guid = guid,
                    bitsPerPixel = u8(d, 21),
                )
                fb.variableSize = u8(d, 27)
                builder.formats.add(fb)
                return fb
            }
            0x12 -> {
                if (len < 24) {
                    warn("VS format stream_based too short")
                    return prev
                }
                val guid = guidToString(d, 4)
                val fb = FormatBuilder(
                    formatIndex = u8(d, 3),
                    formatType = 0x12,
                    formatName = "stream_based",
                    guid = guid,
                    bitsPerPixel = null,
                )
                fb.packetLength = le32(d, 20)
                builder.formats.add(fb)
                return fb
            }
            0x05, 0x07, 0x11 -> {
                val expected = when (subtype) {
                    0x05 -> 0x04
                    0x07 -> 0x06
                    else -> 0x10
                }
                if (prev == null || prev.formatType != expected) {
                    warn("VS frame subtype 0x${hex2(subtype)} without matching format")
                    return prev
                }
                if (len < 26) {
                    warn("VS frame descriptor too short")
                    return prev
                }
                val frame = if (subtype == 0x11) {
                    parseFrameBasedFrame(d, len, warn)
                } else {
                    parseFrame(d, len, warn)
                }
                if (frame != null) prev.frames.add(frame)
            }
            else -> warn("ignored VS subtype 0x${hex2(subtype)}")
        }
        return prev
    }

    private fun parseFrame(d: ByteArray, len: Int, warn: (String) -> Unit): UvcFrame? {
        val frameIndex = u8(d, 3)
        val caps = u8(d, 4)
        val stillImage = (caps and 0x01) != 0
        val fixedFrameRate = (caps and 0x02) != 0
        val width = le16(d, 5)
        val height = le16(d, 7)
        val minBitrate = le32(d, 9)
        val maxBitrate = le32(d, 13)
        val maxFrameBytes = le32(d, 17)
        val defaultInterval = le32(d, 21)
        val intervalType = u8(d, 25)
        val defaultFps = fpsFromInterval(defaultInterval)

        if (intervalType == 0) {
            if (len < 38) {
                warn("VS frame continuous interval descriptor too short")
                return UvcFrame(
                    frameIndex = frameIndex,
                    width = width,
                    height = height,
                    minBitrateBps = minBitrate,
                    maxBitrateBps = maxBitrate,
                    maxFrameBytes = maxFrameBytes,
                    defaultInterval100ns = defaultInterval,
                    continuous = true,
                    fpsList = emptyList(),
                    minFps = null,
                    maxFps = null,
                    defaultFps = defaultFps,
                    stillImage = stillImage,
                    fixedFrameRate = fixedFrameRate,
                )
            }
            val minInterval = le32(d, 26)
            val maxInterval = le32(d, 30)
            return UvcFrame(
                frameIndex = frameIndex,
                width = width,
                height = height,
                minBitrateBps = minBitrate,
                maxBitrateBps = maxBitrate,
                maxFrameBytes = maxFrameBytes,
                defaultInterval100ns = defaultInterval,
                continuous = true,
                fpsList = emptyList(),
                minFps = fpsFromInterval(maxInterval),
                maxFps = fpsFromInterval(minInterval),
                defaultFps = defaultFps,
                stillImage = stillImage,
                fixedFrameRate = fixedFrameRate,
            )
        }

        val count = intervalType
        val available = maxOf(0, (len - 26) / 4)
        val toRead = minOf(count, available)
        if (toRead < count) {
            warn("VS frame intervals truncated")
        }
        val fpsList = ArrayList<Double>()
        for (k in 0 until toRead) {
            val iv = le32(d, 26 + k * 4)
            fpsFromInterval(iv)?.let { fpsList.add(it) }
        }
        return UvcFrame(
            frameIndex = frameIndex,
            width = width,
            height = height,
            minBitrateBps = minBitrate,
            maxBitrateBps = maxBitrate,
            maxFrameBytes = maxFrameBytes,
            defaultInterval100ns = defaultInterval,
            continuous = false,
            fpsList = fpsList,
            minFps = fpsList.minOrNull(),
            maxFps = fpsList.maxOrNull(),
            defaultFps = defaultFps,
            stillImage = stillImage,
            fixedFrameRate = fixedFrameRate,
        )
    }

    private fun parseFrameBasedFrame(d: ByteArray, len: Int, warn: (String) -> Unit): UvcFrame? {
        val frameIndex = u8(d, 3)
        val caps = u8(d, 4)
        val stillImage = (caps and 0x01) != 0
        val fixedFrameRate = (caps and 0x02) != 0
        val width = le16(d, 5)
        val height = le16(d, 7)
        val minBitrate = le32(d, 9)
        val maxBitrate = le32(d, 13)
        val defaultInterval = le32(d, 17)
        val intervalType = u8(d, 21)
        val defaultFps = fpsFromInterval(defaultInterval)

        if (intervalType == 0) {
            if (len < 38) {
                warn("VS frame continuous interval descriptor too short")
                return UvcFrame(
                    frameIndex = frameIndex,
                    width = width,
                    height = height,
                    minBitrateBps = minBitrate,
                    maxBitrateBps = maxBitrate,
                    maxFrameBytes = 0L,
                    defaultInterval100ns = defaultInterval,
                    continuous = true,
                    fpsList = emptyList(),
                    minFps = null,
                    maxFps = null,
                    defaultFps = defaultFps,
                    stillImage = stillImage,
                    fixedFrameRate = fixedFrameRate,
                )
            }
            val minInterval = le32(d, 26)
            val maxInterval = le32(d, 30)
            return UvcFrame(
                frameIndex = frameIndex,
                width = width,
                height = height,
                minBitrateBps = minBitrate,
                maxBitrateBps = maxBitrate,
                maxFrameBytes = 0L,
                defaultInterval100ns = defaultInterval,
                continuous = true,
                fpsList = emptyList(),
                minFps = fpsFromInterval(maxInterval),
                maxFps = fpsFromInterval(minInterval),
                defaultFps = defaultFps,
                stillImage = stillImage,
                fixedFrameRate = fixedFrameRate,
            )
        }

        val count = intervalType
        val available = maxOf(0, (len - 26) / 4)
        val toRead = minOf(count, available)
        if (toRead < count) {
            warn("VS frame intervals truncated")
        }
        val fpsList = ArrayList<Double>()
        for (k in 0 until toRead) {
            val iv = le32(d, 26 + k * 4)
            fpsFromInterval(iv)?.let { fpsList.add(it) }
        }
        return UvcFrame(
            frameIndex = frameIndex,
            width = width,
            height = height,
            minBitrateBps = minBitrate,
            maxBitrateBps = maxBitrate,
            maxFrameBytes = 0L,
            defaultInterval100ns = defaultInterval,
            continuous = false,
            fpsList = fpsList,
            minFps = fpsList.minOrNull(),
            maxFps = fpsList.maxOrNull(),
            defaultFps = defaultFps,
            stillImage = stillImage,
            fixedFrameRate = fixedFrameRate,
        )
    }

    /* ----------------------------- GUID / fps --------------------------- */

    fun guidToString(bytes: ByteArray, offset: Int): String? {
        if (offset < 0 || offset > bytes.size - 16) return null
        val data1 = (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
        val data2 = (bytes[offset + 4].toInt() and 0xFF) or
            ((bytes[offset + 5].toInt() and 0xFF) shl 8)
        val data3 = (bytes[offset + 6].toInt() and 0xFF) or
            ((bytes[offset + 7].toInt() and 0xFF) shl 8)
        val d4 = (8..15).joinToString("") { hex2(bytes[offset + it].toInt()) }
        val s1 = data1.toString(16).uppercase(Locale.ROOT).padStart(8, '0')
        val s2 = data2.toString(16).uppercase(Locale.ROOT).padStart(4, '0')
        val s3 = data3.toString(16).uppercase(Locale.ROOT).padStart(4, '0')
        return "$s1-$s2-$s3-${d4.substring(0, 4)}-${d4.substring(4)}"
    }

    fun formatNameForGuid(guid: String): String = when (guid.uppercase(Locale.ROOT)) {
        "32595559-0000-0010-8000-00AA00389B71" -> "YUY2"
        "56595559-0000-0010-8000-00AA00389B71" -> "YUYV"
        "59565955-0000-0010-8000-00AA00389B71" -> "UYVY"
        "3231564E-0000-0010-8000-00AA00389B71" -> "NV12"
        "34363248-0000-0010-8000-00AA00389B71" -> "H264"
        "47504A4D-0000-0010-8000-00AA00389B71" -> "MJPG"
        else -> "unknown"
    }

    fun fpsFromInterval(interval100ns: Long): Double? {
        if (interval100ns <= 0L) return null
        return round2(10_000_000.0 / interval100ns.toDouble())
    }

    /* --------------------------- control names -------------------------- */

    private val CAMERA_CONTROL_NAMES: List<String?> = listOf(
        "Scanning Mode",
        "Auto-Exposure Mode",
        "Auto-Exposure Priority",
        "Exposure Time (Absolute)",
        "Exposure Time (Relative)",
        "Focus (Absolute)",
        "Focus (Relative)",
        "Iris (Absolute)",
        "Iris (Relative)",
        "Zoom (Absolute)",
        "Zoom (Relative)",
        "PanTilt (Absolute)",
        "PanTilt (Relative)",
        "Roll (Absolute)",
        "Roll (Relative)",
        null,
        null,
        "Focus, Auto",
        "Privacy",
        "Focus, Simple",
        "Window",
        "Region of Interest",
        null,
        null,
    )

    private val PROCESSING_CONTROL_NAMES = listOf(
        "Brightness",
        "Contrast",
        "Hue",
        "Saturation",
        "Sharpness",
        "Gamma",
        "White Balance Temperature",
        "White Balance Component",
        "Backlight Compensation",
        "Gain",
        "Power Line Frequency",
        "Hue, Auto",
        "White Balance Temperature, Auto",
        "White Balance Component, Auto",
        "Digital Multiplier",
        "Digital Multiplier Limit",
        "Analog Video Standard",
        "Analog Video Lock Status",
        "Contrast, Auto",
    )

    fun cameraControlNames(bits: Long): List<String> {
        val out = ArrayList<String>()
        for (i in CAMERA_CONTROL_NAMES.indices) {
            if (((bits ushr i) and 1L) == 1L) {
                CAMERA_CONTROL_NAMES[i]?.let { out.add(it) }
            }
        }
        return out
    }

    fun processingControlNames(bits: Long): List<String> {
        val out = ArrayList<String>()
        for (i in PROCESSING_CONTROL_NAMES.indices) {
            if (((bits ushr i) and 1L) == 1L) {
                out.add(PROCESSING_CONTROL_NAMES[i])
            }
        }
        return out
    }

    /* ---------------------------- feasibility --------------------------- */

    fun feasibility(interfaces: List<UvcInterfaceInfo>): String {
        val uvc = interfaces.filter { it.interfaceClass == 0x0E }
        if (uvc.isEmpty()) return "no_uvc_interface"
        val vs = uvc.filter { it.interfaceSubclass == 0x02 }
        val hasBulkIn = vs.any { iface ->
            iface.endpoints.any { it.directionIn && it.transferType == 2 }
        }
        if (hasBulkIn) return "bulk_capture_possible"
        val hasIsoIn = vs.any { iface ->
            iface.endpoints.any { it.directionIn && it.transferType == 1 }
        }
        if (hasIsoIn) return "isochronous_only"
        return "no_streaming_endpoint"
    }

    fun feasibilityNote(feasibility: String): String = when (feasibility) {
        "bulk_capture_possible" -> "设备提供 bulk IN 流端点，理论上可用 bulkTransfer 取流（本工具只探测不取流）"
        "isochronous_only" -> "视频流端点只有等时（isochronous）传输；Android UsbDeviceConnection 没有等时传输 API，本机无法取流，仅报告描述符能力"
        "no_streaming_endpoint" -> "发现了 UVC 接口但没有可用的视频流 IN 端点（可能尚未设置 alternate setting 或非标准实现）"
        else -> "当前配置里没有 USB 视频类（class 0x0E）接口"
    }

    /* --------------------------- candidate select ----------------------- */

    fun selectCandidate(
        candidates: List<UvcCandidate>,
        deviceId: Int?,
        vidPid: String?,
    ): UvcSelection {
        if (deviceId != null) {
            val hit = candidates.firstOrNull { it.deviceId == deviceId }
            return if (hit != null) {
                UvcSelection(hit.deviceId, null)
            } else {
                UvcSelection(null, "未找到 deviceId=$deviceId 的 UVC 设备")
            }
        }
        if (vidPid != null) {
            val norm = vidPid.trim().lowercase(Locale.ROOT)
            val parts = norm.split(":")
            val vid = parts.getOrNull(0)?.toIntOrNull(16)
            val pid = parts.getOrNull(1)?.toIntOrNull(16)
            val matches = if (parts.size == 2 && vid != null && pid != null) {
                candidates.filter { it.vid == vid && it.pid == pid }
            } else {
                emptyList()
            }
            return when {
                matches.isEmpty() -> UvcSelection(null, "未找到 VID:PID=$vidPid 的 UVC 设备")
                matches.size > 1 -> UvcSelection(
                    null,
                    "有多台 VID:PID=$vidPid 的 UVC 设备，请用 device_id 指定",
                )
                else -> UvcSelection(matches[0].deviceId, null)
            }
        }
        return when {
            candidates.isEmpty() -> UvcSelection(null, "未发现 USB 视频类（UVC）设备")
            candidates.size == 1 -> UvcSelection(candidates[0].deviceId, null)
            else -> UvcSelection(null, "发现多台 UVC 设备，请用 device_id 或 vid_pid 指定")
        }
    }

    /* ------------------------------ parseArgs --------------------------- */

    private fun failArgs(error: String): UvcArgs = UvcArgs("probe", null, null, error)

    fun parseArgs(args: JsonObject): UvcArgs {
        var action = "probe"
        val actionRaw: JsonElement? = args["action"]
        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return failArgs("action 必须为字符串 list 或 probe")
            }
            val a = p.content
            if (a != "list" && a != "probe") {
                return failArgs("action 仅支持 list 或 probe")
            }
            action = a
        }

        var deviceId: Int? = null
        val deviceRaw: JsonElement? = args["device_id"]
        if (deviceRaw != null && deviceRaw !is JsonNull) {
            val p = deviceRaw as? JsonPrimitive
            if (p == null || p.isString) {
                return failArgs("device_id 必须为整数")
            }
            val v = p.content.toIntOrNull() ?: return failArgs("device_id 必须为整数")
            if (v <= 0) return failArgs("device_id 必须为正整数")
            deviceId = v
        }

        var vidPid: String? = null
        val vidRaw: JsonElement? = args["vid_pid"]
        if (vidRaw != null && vidRaw !is JsonNull) {
            val p = vidRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return failArgs("vid_pid 必须为字符串")
            }
            val trimmed = p.content.trim()
            if (!VID_PID_REGEX.matches(trimmed)) {
                return failArgs("vid_pid 格式应为 xxxx:yyyy（4 位十六进制冒号分隔，如 046d:0825）")
            }
            vidPid = trimmed.lowercase(Locale.ROOT)
        }

        if (deviceId != null && vidPid != null) {
            return failArgs("device_id 与 vid_pid 只能二选一")
        }
        return UvcArgs(action, deviceId, vidPid, null)
    }

    /* ------------------------------- LIMITS ----------------------------- */

    val LIMITS: List<String> = listOf(
        "只读探测：只读取 USB 配置描述符，不 claim 接口、不发送 UVC 类控制请求（如 VS PROBE/COMMIT）、不改摄像头参数、不取流、不落盘。",
        "Android UsbDeviceConnection 没有等时（isochronous）传输 API：摄像头视频流走等时端点时本机无法取流，仅能给出描述符层面的能力清单，feasibility 字段如实标注。",
        "描述符解析按 UVC 1.1/1.5 常见 VC/VS 描述符；UVC 1.5 的 H264（0x13/0x14）、VP8、simulcast 等子类型与厂商私有描述符按未知子类型忽略并计入 warnings，不猜测含义。",
        "分辨率/帧率/码率取自设备自报描述符，不代表实际出图质量、真实帧率或驱动兼容性；摄像头终端焦距字段是设备自定义单位的原始值，不保证为毫米。",
        "不解析字符串描述符（产品名/厂商名由 Android UsbManager 提供），不解析 HID/音频等其它类描述符。",
        "需要 USB 设备权限对话框（先 otg_request(permission=usb)）；部分 ROM 或充电口不提供 USB host，或设备未枚举时看不到摄像头。",
        "只读取配置索引 0（GET_DESCRIPTOR Configuration index 0）的配置描述符，不枚举其它配置，也不读取当前活动配置值；复合设备（UVC+UAC 等）只解读其中的视频类部分。",
    )
}
