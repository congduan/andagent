package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UvcCaptureRulesTest {

    /* ------------------------------ helpers ----------------------------- */

    private fun args(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private fun ep(
        address: Int,
        transferType: Int,
        directionIn: Boolean = (address and 0x80) != 0,
    ): UvcEndpoint = UvcEndpoint(
        address = address,
        directionIn = directionIn,
        endpointNumber = address and 0x0F,
        transferType = transferType,
        transferTypeName = when (transferType) {
            0 -> "control"
            1 -> "isochronous"
            2 -> "bulk"
            3 -> "interrupt"
            else -> "unknown"
        },
        maxPacketSize = 512,
        transactionsPerMicroframeCode = 0,
        interval = 1,
    )

    private fun iface(
        number: Int,
        alt: Int,
        endpoints: List<UvcEndpoint> = emptyList(),
        cls: Int = 0x0E,
        sub: Int = 0x02,
    ): UvcInterfaceInfo = UvcInterfaceInfo(
        number = number,
        altSetting = alt,
        endpointCount = endpoints.size,
        interfaceClass = cls,
        interfaceSubclass = sub,
        interfaceProtocol = 0,
        className = if (cls == 0x0E) "video" else "class",
        endpoints = endpoints,
    )

    private fun frame(
        index: Int,
        width: Int,
        height: Int,
        defaultInterval: Long = 333333L,
        fps: List<Double> = emptyList(),
    ): UvcFrame = UvcFrame(
        frameIndex = index,
        width = width,
        height = height,
        minBitrateBps = 0L,
        maxBitrateBps = 0L,
        maxFrameBytes = 0L,
        defaultInterval100ns = defaultInterval,
        continuous = fps.isEmpty(),
        fpsList = fps,
        minFps = fps.minOrNull(),
        maxFps = fps.maxOrNull(),
        defaultFps = null,
        stillImage = false,
        fixedFrameRate = false,
    )

    private fun fmt(
        index: Int,
        type: Int = 0x06,
        name: String = if (type == 0x06) "MJPEG" else "YUY2",
        frames: List<UvcFrame> = emptyList(),
    ): UvcFormat = UvcFormat(
        formatIndex = index,
        formatType = type,
        formatName = name,
        guid = null,
        bitsPerPixel = null,
        colorPrimaries = null,
        frames = frames,
    )

    private fun streaming(
        ifaceNumber: Int = 1,
        alt: Int = 0,
        epAddress: String = "0x81",
        epType: String = "bulk",
        formats: List<UvcFormat> = emptyList(),
    ): UvcStreamingInfo = UvcStreamingInfo(
        interfaceNumber = ifaceNumber,
        altSetting = alt,
        endpointAddress = epAddress,
        endpointTransferType = epType,
        bmInfo = 0,
        terminalLink = 1,
        stillCaptureMethod = 0,
        triggerSupport = 0,
        triggerUsage = 0,
        formatCount = formats.size,
        formats = formats,
    )

    private fun report(
        interfaces: List<UvcInterfaceInfo>,
        streamingList: List<UvcStreamingInfo>,
    ): UvcReport = UvcReport(
        numInterfaces = interfaces.size,
        configValue = 1,
        selfPowered = false,
        remoteWakeup = false,
        maxPowerMa = 100,
        interfaces = interfaces,
        control = null,
        streaming = streamingList,
        warnings = emptyList(),
        feasibility = "bulk_capture_possible",
        feasibilityNote = "",
        cameraControls = emptyList(),
        processingControls = emptyList(),
    )

    private fun payload(headerLen: Int, info: Int, data: ByteArray): ByteArray {
        val out = ByteArray(headerLen + data.size)
        out[0] = headerLen.toByte()
        if (out.size > 1) out[1] = info.toByte()
        for (i in data.indices) out[headerLen + i] = data[i]
        return out
    }

    private fun ctrl(
        bmHint: Int = 0,
        format: Int = 1,
        frame: Int = 1,
        interval: Long = 333333L,
        keyRate: Int = 10,
        pRate: Int = 20,
        quality: Int = 30,
        windowSize: Int = 40,
        delay: Int = 50,
        maxFrame: Long = 0x01020304L,
        maxPayload: Long = 0x05060708L,
        clock: Long = 48000000L,
        framingInfo: Int = 0x01,
        preferred: Int = 0x11,
        minVer: Int = 0x01,
        maxVer: Int = 0x11,
    ): UvcStreamingControl = UvcStreamingControl(
        bmHint = bmHint,
        bFormatIndex = format,
        bFrameIndex = frame,
        dwFrameInterval = interval,
        wKeyFrameRate = keyRate,
        wPFrameRate = pRate,
        wCompQuality = quality,
        wCompWindowSize = windowSize,
        wDelay = delay,
        dwMaxVideoFrameSize = maxFrame,
        dwMaxPayloadTransferSize = maxPayload,
        dwClockFrequency = clock,
        bmFramingInfo = framingInfo,
        bPreferredVersion = preferred,
        bMinVersion = minVer,
        bMaxVersion = maxVer,
    )

    /* --------------------------- parseArgs tests ------------------------- */

    @Test
    fun parseArgsDefaults() {
        val a = UvcCaptureRules.parseArgs(args("{}"))
        assertNull(a.error)
        assertNull(a.deviceId)
        assertNull(a.vidPid)
        assertNull(a.formatIndex)
        assertNull(a.frameIndex)
        assertEquals(1, a.frames)
        assertEquals(8000, a.timeoutMs)
    }

    @Test
    fun parseArgsNullsTreatedAsMissing() {
        val a = UvcCaptureRules.parseArgs(
            args("""{"device_id":null,"vid_pid":null,"format_index":null,"frame_index":null,"frames":null,"timeout_ms":null}"""),
        )
        assertNull(a.error)
        assertNull(a.deviceId)
        assertNull(a.vidPid)
        assertNull(a.formatIndex)
        assertNull(a.frameIndex)
        assertEquals(1, a.frames)
        assertEquals(8000, a.timeoutMs)
    }

    @Test
    fun parseArgsValidAllFields() {
        val a = UvcCaptureRules.parseArgs(
            args("""{"device_id":3,"format_index":2,"frame_index":4,"frames":5,"timeout_ms":12000}"""),
        )
        assertNull(a.error)
        assertEquals(3, a.deviceId)
        assertEquals(2, a.formatIndex)
        assertEquals(4, a.frameIndex)
        assertEquals(5, a.frames)
        assertEquals(12000, a.timeoutMs)
    }

    @Test
    fun parseArgsDeviceIdZeroRejected() {
        assertEquals("device_id 必须为正整数", UvcCaptureRules.parseArgs(args("""{"device_id":0}""")).error)
    }

    @Test
    fun parseArgsDeviceIdNegativeRejected() {
        assertEquals("device_id 必须为正整数", UvcCaptureRules.parseArgs(args("""{"device_id":-2}""")).error)
    }

    @Test
    fun parseArgsDeviceIdStringRejected() {
        assertEquals("device_id 必须为整数", UvcCaptureRules.parseArgs(args("""{"device_id":"3"}""")).error)
    }

    @Test
    fun parseArgsDeviceIdBooleanRejected() {
        assertEquals("device_id 必须为整数", UvcCaptureRules.parseArgs(args("""{"device_id":true}""")).error)
    }

    @Test
    fun parseArgsDeviceIdDecimalRejected() {
        assertEquals("device_id 必须为整数", UvcCaptureRules.parseArgs(args("""{"device_id":1.5}""")).error)
    }

    @Test
    fun parseArgsDeviceIdArrayRejected() {
        assertEquals("device_id 必须为整数", UvcCaptureRules.parseArgs(args("""{"device_id":[1]}""")).error)
    }

    @Test
    fun parseArgsDeviceIdObjectRejected() {
        assertEquals("device_id 必须为整数", UvcCaptureRules.parseArgs(args("""{"device_id":{"x":1}}""")).error)
    }

    @Test
    fun parseArgsVidPidValidNormalizedLowercase() {
        val a = UvcCaptureRules.parseArgs(args("""{"vid_pid":" 046D:0825 "}"""))
        assertNull(a.error)
        assertEquals("046d:0825", a.vidPid)
        assertNull(a.deviceId)
    }

    @Test
    fun parseArgsVidPidIntRejected() {
        assertEquals("vid_pid 必须为字符串", UvcCaptureRules.parseArgs(args("""{"vid_pid":1234}""")).error)
    }

    @Test
    fun parseArgsVidPidBooleanRejected() {
        assertEquals("vid_pid 必须为字符串", UvcCaptureRules.parseArgs(args("""{"vid_pid":true}""")).error)
    }

    @Test
    fun parseArgsVidPidBadFormatRejected() {
        assertEquals(
            "vid_pid 格式应为 xxxx:yyyy（4 位十六进制冒号分隔，如 046d:0825）",
            UvcCaptureRules.parseArgs(args("""{"vid_pid":"046d-0825"}""")).error,
        )
        assertEquals(
            "vid_pid 格式应为 xxxx:yyyy（4 位十六进制冒号分隔，如 046d:0825）",
            UvcCaptureRules.parseArgs(args("""{"vid_pid":"46d:825"}""")).error,
        )
    }

    @Test
    fun parseArgsDeviceIdAndVidPidConflict() {
        assertEquals(
            "device_id 与 vid_pid 只能二选一",
            UvcCaptureRules.parseArgs(args("""{"device_id":1,"vid_pid":"046d:0825"}""")).error,
        )
    }

    @Test
    fun parseArgsFormatIndexValid() {
        val a = UvcCaptureRules.parseArgs(args("""{"format_index":2}"""))
        assertNull(a.error)
        assertEquals(2, a.formatIndex)
    }

    @Test
    fun parseArgsFormatIndexZeroRejected() {
        assertEquals(
            "format_index 必须为正整数",
            UvcCaptureRules.parseArgs(args("""{"format_index":0}""")).error,
        )
    }

    @Test
    fun parseArgsFormatIndexStringRejected() {
        assertEquals(
            "format_index 必须为整数",
            UvcCaptureRules.parseArgs(args("""{"format_index":"1"}""")).error,
        )
    }

    @Test
    fun parseArgsFrameIndexValid() {
        val a = UvcCaptureRules.parseArgs(args("""{"frame_index":4}"""))
        assertNull(a.error)
        assertEquals(4, a.frameIndex)
    }

    @Test
    fun parseArgsFrameIndexZeroRejected() {
        assertEquals(
            "frame_index 必须为正整数",
            UvcCaptureRules.parseArgs(args("""{"frame_index":0}""")).error,
        )
    }

    @Test
    fun parseArgsFrameIndexBooleanRejected() {
        assertEquals(
            "frame_index 必须为整数",
            UvcCaptureRules.parseArgs(args("""{"frame_index":false}""")).error,
        )
    }

    @Test
    fun parseArgsFramesBoundsAccepted() {
        val low = UvcCaptureRules.parseArgs(args("""{"frames":1}"""))
        assertNull(low.error)
        assertEquals(1, low.frames)
        val high = UvcCaptureRules.parseArgs(args("""{"frames":10}"""))
        assertNull(high.error)
        assertEquals(10, high.frames)
    }

    @Test
    fun parseArgsFramesZeroRejected() {
        assertEquals(
            "frames 需为 1-10 的整数",
            UvcCaptureRules.parseArgs(args("""{"frames":0}""")).error,
        )
    }

    @Test
    fun parseArgsFramesTooLargeRejected() {
        assertEquals(
            "frames 需为 1-10 的整数",
            UvcCaptureRules.parseArgs(args("""{"frames":11}""")).error,
        )
    }

    @Test
    fun parseArgsFramesNegativeRejected() {
        assertEquals(
            "frames 需为 1-10 的整数",
            UvcCaptureRules.parseArgs(args("""{"frames":-1}""")).error,
        )
    }

    @Test
    fun parseArgsFramesStringRejected() {
        assertEquals(
            "frames 必须为整数",
            UvcCaptureRules.parseArgs(args("""{"frames":"3"}""")).error,
        )
    }

    @Test
    fun parseArgsFramesDecimalRejected() {
        assertEquals(
            "frames 必须为整数",
            UvcCaptureRules.parseArgs(args("""{"frames":2.5}""")).error,
        )
    }

    @Test
    fun parseArgsTimeoutBoundsAccepted() {
        val low = UvcCaptureRules.parseArgs(args("""{"timeout_ms":1000}"""))
        assertNull(low.error)
        assertEquals(1000, low.timeoutMs)
        val high = UvcCaptureRules.parseArgs(args("""{"timeout_ms":30000}"""))
        assertNull(high.error)
        assertEquals(30000, high.timeoutMs)
    }

    @Test
    fun parseArgsTimeoutTooSmallRejected() {
        assertEquals(
            "timeout_ms 需为 1000-30000 的整数",
            UvcCaptureRules.parseArgs(args("""{"timeout_ms":999}""")).error,
        )
    }

    @Test
    fun parseArgsTimeoutTooLargeRejected() {
        assertEquals(
            "timeout_ms 需为 1000-30000 的整数",
            UvcCaptureRules.parseArgs(args("""{"timeout_ms":30001}""")).error,
        )
    }

    @Test
    fun parseArgsTimeoutStringRejected() {
        assertEquals(
            "timeout_ms 必须为整数",
            UvcCaptureRules.parseArgs(args("""{"timeout_ms":"8000"}""")).error,
        )
    }

    /* --------------------------- streaming pick -------------------------- */

    @Test
    fun pickStreamingTargetResolvesEndpointAltSettingFromInterfaces() {
        val r = report(
            interfaces = listOf(
                iface(1, 0, emptyList()),
                iface(1, 1, listOf(ep(0x81, 2))),
            ),
            streamingList = listOf(streaming(1, 0, "0x81", "bulk")),
        )
        val p = UvcCaptureRules.pickStreamingTarget(r)
        assertNull(p.error)
        assertNotNull(p.streaming)
        assertEquals(1, p.altSetting)
        assertEquals(0x81, p.endpointAddress)
    }

    @Test
    fun pickStreamingTargetIsochronousOnlyError() {
        val r = report(
            interfaces = listOf(
                iface(1, 0, emptyList()),
                iface(1, 1, listOf(ep(0x81, 1))),
            ),
            streamingList = listOf(streaming(1, 0, "0x81", "isochronous")),
        )
        val p = UvcCaptureRules.pickStreamingTarget(r)
        assertNull(p.streaming)
        assertEquals(
            "未在配置描述符中找到视频流接口的 bulk IN 端点（等时端点设备在 Android 上无法取流；先用 usb_uvc_probe 查看 feasibility）",
            p.error,
        )
    }

    @Test
    fun pickStreamingTargetSkipsIsochronousAndPicksLaterBulk() {
        val r = report(
            interfaces = listOf(
                iface(1, 0, emptyList()),
                iface(1, 1, listOf(ep(0x81, 1))),
                iface(2, 0, emptyList()),
                iface(2, 1, listOf(ep(0x82, 2))),
            ),
            streamingList = listOf(
                streaming(1, 0, "0x81", "isochronous"),
                streaming(2, 0, "0x82", "bulk"),
            ),
        )
        val p = UvcCaptureRules.pickStreamingTarget(r)
        assertNull(p.error)
        assertEquals(2, p.streaming?.interfaceNumber)
        assertEquals(1, p.altSetting)
        assertEquals(0x82, p.endpointAddress)
    }

    @Test
    fun pickStreamingTargetRejectsBulkOutOnly() {
        val r = report(
            interfaces = listOf(
                iface(1, 0, emptyList()),
                iface(1, 1, listOf(ep(0x01, 2, directionIn = false))),
            ),
            streamingList = listOf(streaming(1, 0, "0x01", "bulk")),
        )
        val p = UvcCaptureRules.pickStreamingTarget(r)
        assertNull(p.streaming)
        assertNotNull(p.error)
    }

    @Test
    fun pickStreamingTargetNoStreamingEntries() {
        val r = report(
            interfaces = listOf(iface(1, 0, emptyList())),
            streamingList = emptyList(),
        )
        val p = UvcCaptureRules.pickStreamingTarget(r)
        assertNull(p.streaming)
        assertNotNull(p.error)
    }

    @Test
    fun pickStreamingTargetEmptyEndpointAddressFallsBackToFirstBulkIn() {
        val r = report(
            interfaces = listOf(
                iface(1, 0, emptyList()),
                iface(1, 1, listOf(ep(0x83, 2))),
            ),
            streamingList = listOf(streaming(1, 0, "", "unknown")),
        )
        val p = UvcCaptureRules.pickStreamingTarget(r)
        assertNull(p.error)
        assertEquals(1, p.altSetting)
        assertEquals(0x83, p.endpointAddress)
    }

    /* ----------------------------- format pick --------------------------- */

    @Test
    fun pickFormatSpecifiedMjpeg() {
        val s = streaming(
            formats = listOf(
                fmt(1, 0x04, "YUY2"),
                fmt(2, 0x06, "MJPEG"),
            ),
        )
        val p = UvcCaptureRules.pickFormat(s, 2)
        assertNull(p.error)
        assertEquals(2, p.format?.formatIndex)
    }

    @Test
    fun pickFormatSpecifiedMissing() {
        val s = streaming(formats = listOf(fmt(1, 0x06, "MJPEG")))
        val p = UvcCaptureRules.pickFormat(s, 9)
        assertNull(p.format)
        assertEquals("未找到 format_index=9 的格式", p.error)
    }

    @Test
    fun pickFormatSpecifiedNonMjpegRejected() {
        val s = streaming(formats = listOf(fmt(1, 0x04, "YUY2")))
        val p = UvcCaptureRules.pickFormat(s, 1)
        assertNull(p.format)
        assertEquals(
            "所选格式为 YUY2，仅支持 MJPEG（formatType 0x06）；请用 format_index 指定 MJPEG 格式",
            p.error,
        )
    }

    @Test
    fun pickFormatDefaultPicksFirstMjpeg() {
        val s = streaming(
            formats = listOf(
                fmt(1, 0x04, "YUY2"),
                fmt(2, 0x06, "MJPEG"),
                fmt(3, 0x06, "MJPEG"),
            ),
        )
        val p = UvcCaptureRules.pickFormat(s, null)
        assertNull(p.error)
        assertEquals(2, p.format?.formatIndex)
    }

    @Test
    fun pickFormatDefaultNoMjpegError() {
        val s = streaming(formats = listOf(fmt(1, 0x04, "YUY2")))
        val p = UvcCaptureRules.pickFormat(s, null)
        assertNull(p.format)
        assertEquals("该摄像头没有 MJPEG 格式（formatType 0x06），本工具不转码其它格式", p.error)
    }

    /* ------------------------------ frame pick --------------------------- */

    @Test
    fun pickFrameSpecifiedFound() {
        val f = fmt(2, frames = listOf(frame(1, 640, 480), frame(2, 1280, 720)))
        val p = UvcCaptureRules.pickFrame(f, 1)
        assertNull(p.error)
        assertEquals(1, p.frame?.frameIndex)
    }

    @Test
    fun pickFrameSpecifiedMissing() {
        val f = fmt(2, frames = listOf(frame(1, 640, 480)))
        val p = UvcCaptureRules.pickFrame(f, 9)
        assertNull(p.frame)
        assertEquals("格式 2 未找到 frame_index=9 的帧", p.error)
    }

    @Test
    fun pickFrameDefaultPicksLargestResolution() {
        val f = fmt(
            2,
            frames = listOf(
                frame(1, 640, 480),
                frame(2, 1280, 720),
                frame(3, 800, 600),
            ),
        )
        val p = UvcCaptureRules.pickFrame(f, null)
        assertNull(p.error)
        assertEquals(2, p.frame?.frameIndex)
    }

    @Test
    fun pickFrameDefaultTieUsesSmallestFrameIndex() {
        val f = fmt(
            2,
            frames = listOf(
                frame(2, 640, 480),
                frame(1, 800, 384),
                frame(3, 1024, 300),
            ),
        )
        val p = UvcCaptureRules.pickFrame(f, null)
        assertNull(p.error)
        assertEquals(1, p.frame?.frameIndex)
    }

    @Test
    fun pickFrameDefaultEmptyFrames() {
        val f = fmt(2, frames = emptyList())
        val p = UvcCaptureRules.pickFrame(f, null)
        assertNull(p.frame)
        assertEquals("格式 2 没有可用帧", p.error)
    }

    /* -------------------------- frame interval --------------------------- */

    @Test
    fun frameIntervalUsesDefaultWhenPositive() {
        assertEquals(666666L, UvcCaptureRules.frameInterval100ns(frame(1, 640, 480, 666666L, listOf(30.0))))
    }

    @Test
    fun frameIntervalFallsBackToFirstPositiveFps() {
        assertEquals(
            333333L,
            UvcCaptureRules.frameInterval100ns(frame(1, 640, 480, 0L, listOf(0.0, -5.0, 30.0, 15.0))),
        )
    }

    @Test
    fun frameIntervalRoundsFpsDivision() {
        assertEquals(333667L, UvcCaptureRules.frameInterval100ns(frame(1, 640, 480, 0L, listOf(29.97))))
    }

    @Test
    fun frameIntervalFallback333333WhenNoUsableFps() {
        assertEquals(333333L, UvcCaptureRules.frameInterval100ns(frame(1, 640, 480, 0L, emptyList())))
        assertEquals(333333L, UvcCaptureRules.frameInterval100ns(frame(1, 640, 480, 0L, listOf(0.0, -1.0))))
    }

    /* ------------------------ streaming control -------------------------- */

    @Test
    fun streamingControlEncodeDecodeRoundtrip() {
        val c = ctrl(
            bmHint = 0x0001,
            format = 2,
            frame = 3,
            interval = 333333L,
            maxFrame = 0x11223344L,
            maxPayload = 0x55667788L,
            clock = 0x0A0B0C0DL,
        )
        val bytes = UvcCaptureRules.encodeStreamingControl(c)
        assertEquals(34, bytes.size)
        assertEquals(c, UvcCaptureRules.parseStreamingControl(bytes))
    }

    @Test
    fun streamingControlLittleEndianOffsets() {
        val c = ctrl(
            bmHint = 0x0001,
            format = 2,
            frame = 3,
            interval = 0x01020304L,
            keyRate = 0x0506,
            pRate = 0x0708,
            quality = 0x090A,
            windowSize = 0x0B0C,
            delay = 0x0D0E,
            maxFrame = 0x0F101112L,
            maxPayload = 0x13141516L,
            clock = 0x1718191AL,
            framingInfo = 0x1B,
            preferred = 0x1C,
            minVer = 0x1D,
            maxVer = 0x1E,
        )
        val b = UvcCaptureRules.encodeStreamingControl(c)
        assertArrayEquals(
            byteArrayOf(
                0x01, 0x00,
                0x02, 0x03,
                0x04, 0x03, 0x02, 0x01,
                0x06, 0x05,
                0x08, 0x07,
                0x0A, 0x09,
                0x0C, 0x0B,
                0x0E, 0x0D,
                0x12, 0x11, 0x10, 0x0F,
                0x16, 0x15, 0x14, 0x13,
                0x1A, 0x19, 0x18, 0x17,
                0x1B, 0x1C, 0x1D, 0x1E,
            ),
            b,
        )
    }

    @Test
    fun parseStreamingControlTooShortReturnsNull() {
        assertNull(UvcCaptureRules.parseStreamingControl(ByteArray(33)))
    }

    @Test
    fun parseStreamingControlZeros() {
        val c = UvcCaptureRules.parseStreamingControl(ByteArray(34))
        assertNotNull(c)
        assertEquals(0, c?.bmHint)
        assertEquals(0L, c?.dwFrameInterval)
        assertEquals(0L, c?.dwMaxPayloadTransferSize)
    }

    @Test
    fun prepareProbeResetsVersionFieldsAndSetsHintFormatFrameInterval() {
        val base = ctrl(bmHint = 0, format = 1, frame = 1, interval = 333333L)
        val req = UvcCaptureRules.prepareProbe(base, 2, 4, 666666L)
        assertEquals(0x0001, req.bmHint)
        assertEquals(2, req.bFormatIndex)
        assertEquals(4, req.bFrameIndex)
        assertEquals(666666L, req.dwFrameInterval)
        // 首次 SET_CUR 必须清零版本字段。
        assertEquals(0, req.bPreferredVersion)
        assertEquals(0, req.bMinVersion)
        assertEquals(0, req.bMaxVersion)
        // 其余字段沿用 base 原值。
        assertEquals(base.wKeyFrameRate, req.wKeyFrameRate)
        assertEquals(base.wPFrameRate, req.wPFrameRate)
        assertEquals(base.wCompQuality, req.wCompQuality)
        assertEquals(base.wCompWindowSize, req.wCompWindowSize)
        assertEquals(base.wDelay, req.wDelay)
        assertEquals(base.dwMaxVideoFrameSize, req.dwMaxVideoFrameSize)
        assertEquals(base.dwMaxPayloadTransferSize, req.dwMaxPayloadTransferSize)
        assertEquals(base.dwClockFrequency, req.dwClockFrequency)
        assertEquals(base.bmFramingInfo, req.bmFramingInfo)
    }

    @Test
    fun negotiationErrorNullWhenFormatAndFrameMatch() {
        val neg = ctrl(format = 2, frame = 4)
        assertNull(UvcCaptureRules.negotiationError(2, 4, neg))
    }

    @Test
    fun negotiationErrorMismatchExactText() {
        val neg = ctrl(format = 1, frame = 3)
        assertEquals(
            "摄像头协商后格式/帧与请求不一致（请求 format=2 frame=4，协商 format=1 frame=3）",
            UvcCaptureRules.negotiationError(2, 4, neg),
        )
    }

    @Test
    fun bulkBufferSizeClamps() {
        assertEquals(16384, UvcCaptureRules.bulkBufferSize(0L))
        assertEquals(16384, UvcCaptureRules.bulkBufferSize(-1L))
        assertEquals(512, UvcCaptureRules.bulkBufferSize(100L))
        assertEquals(512, UvcCaptureRules.bulkBufferSize(512L))
        assertEquals(4096, UvcCaptureRules.bulkBufferSize(4096L))
        assertEquals(16384, UvcCaptureRules.bulkBufferSize(16384L))
        // 仍截断到上限；但语义是 >16384 已在 VS_COMMIT 前被 payloadSizeError 拒绝，不会走到取流。
        assertEquals(16384, UvcCaptureRules.bulkBufferSize(20480L))
    }

    @Test
    fun payloadSizeErrorBoundaries() {
        assertNull(UvcCaptureRules.payloadSizeError(ctrl(maxPayload = 512L)))
        assertNull(UvcCaptureRules.payloadSizeError(ctrl(maxPayload = 16384L)))

        for (bad in listOf(0L, 511L, 16385L)) {
            val err = UvcCaptureRules.payloadSizeError(ctrl(maxPayload = bad))
            assertNotNull("size=$bad 应被拒绝", err)
            assertTrue("size=$bad 文案应含 dwMaxPayloadTransferSize=", err!!.contains("dwMaxPayloadTransferSize="))
        }
    }

    /* ---------------------------- assembler ------------------------------ */

    @Test
    fun assemblerSinglePacketCompletesFrame() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(2, 0x02, byteArrayOf(1, 2, 3)))
        assertNotNull(out)
        assertArrayEquals(byteArrayOf(1, 2, 3), out)
        assertEquals(1, a.framesCompleted)
        assertEquals(1, a.packetsAccepted)
        assertEquals(0, a.packetsInvalid)
        assertEquals(0, a.framesDropped)
        assertEquals(0, a.framesTruncated)
    }

    @Test
    fun assemblerMultiPacketConcatenates() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2))))
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(3))))
        val out = a.feed(payload(2, 0x02, byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), out)
        assertEquals(1, a.framesCompleted)
        assertEquals(3, a.packetsAccepted)
    }

    @Test
    fun assemblerResetsAfterEofAndStartsNextFrame() {
        val a = UvcFrameAssembler()
        assertArrayEquals(byteArrayOf(1), a.feed(payload(2, 0x02, byteArrayOf(1))))
        assertArrayEquals(byteArrayOf(2, 3), a.feed(payload(2, 0x03, byteArrayOf(2, 3))))
        assertEquals(2, a.framesCompleted)
    }

    @Test
    fun assemblerFidSwitchMarksTruncated() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2))))
        val out = a.feed(payload(2, 0x03, byteArrayOf(3)))
        assertArrayEquals(byteArrayOf(3), out)
        assertEquals(1, a.framesTruncated)
        assertEquals(0, a.framesDropped)
        assertEquals(1, a.framesCompleted)
        assertEquals(2L, a.bytesDiscarded)
    }

    @Test
    fun assemblerFidSwitchOnErrFrameCountsDroppedOnly() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x40, byteArrayOf(1))))
        val out = a.feed(payload(2, 0x03, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), out)
        assertEquals(0, a.framesTruncated)
        assertEquals(1, a.framesDropped)
    }

    @Test
    fun assemblerErrPacketAtEofDropsFrame() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(2, 0x42, byteArrayOf(1, 2)))
        assertNull(out)
        assertEquals(0, a.framesCompleted)
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesTruncated)
    }

    @Test
    fun assemblerErrInMiddleDropsWholeFrame() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1))))
        assertNull(a.feed(payload(2, 0x40, byteArrayOf(2))))
        val out = a.feed(payload(2, 0x02, byteArrayOf(3)))
        assertNull(out)
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesCompleted)
    }

    @Test
    fun assemblerOversizeFrameDroppedAndDoesNotGrow() {
        val a = UvcFrameAssembler(maxFrameBytes = 4)
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2, 3, 4, 5))))
        val out = a.feed(payload(2, 0x02, byteArrayOf(6)))
        assertNull(out)
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesCompleted)
        assertEquals(2, a.packetsAccepted)
        // 第一包数据 5 字节超限即丢弃（5）；第二包因 currentInvalid 丢弃数据 1 字节（+1）；
        // EOF 丢弃当前帧已缓冲数据（buffer 已被 reset，为 0）→ 合计 6。
        assertEquals(6L, a.bytesDiscarded)
    }

    @Test
    fun assemblerExactMaxFrameBytesAccepted() {
        val a = UvcFrameAssembler(maxFrameBytes = 4)
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2, 3, 4))))
        val out = a.feed(payload(2, 0x02, byteArrayOf(5)))
        assertNull(out)
        assertEquals(1, a.framesDropped)
    }

    @Test
    fun assemblerBoundaryMaxFrameBytesCompletes() {
        val a = UvcFrameAssembler(maxFrameBytes = 4)
        val out = a.feed(payload(2, 0x02, byteArrayOf(1, 2, 3, 4)))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), out)
        assertEquals(1, a.framesCompleted)
        assertEquals(0, a.framesDropped)
    }

    @Test
    fun assemblerInvalidHeaderLengthTooSmall() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(byteArrayOf(0, 0, 1)))
        assertNull(a.feed(byteArrayOf(1, 0, 1)))
        assertEquals(2, a.packetsInvalid)
        assertEquals(0, a.packetsAccepted)
    }

    @Test
    fun assemblerInvalidHeaderLengthTooLarge() {
        val a = UvcFrameAssembler()
        val pkt = ByteArray(14)
        pkt[0] = 13
        pkt[1] = 2
        assertNull(a.feed(pkt))
        assertEquals(1, a.packetsInvalid)
    }

    @Test
    fun assemblerInvalidHeaderLongerThanPacket() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(byteArrayOf(5, 2, 1)))
        assertEquals(1, a.packetsInvalid)
        assertEquals(3L, a.bytesDiscarded)
    }

    @Test
    fun assemblerInvalidTooShortPacket() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(byteArrayOf(2)))
        assertNull(a.feed(ByteArray(0)))
        assertEquals(2, a.packetsInvalid)
    }

    @Test
    fun assemblerPtsHeaderTooShortInvalid() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(5, 0x04, byteArrayOf(1))))
        assertEquals(1, a.packetsInvalid)
    }

    @Test
    fun assemblerScrHeaderTooShortInvalid() {
        val a = UvcFrameAssembler()
        // SCR-only 合法最小头长为 8（2 + 6），7 字节头非法。
        assertNull(a.feed(payload(7, 0x08, byteArrayOf(1))))
        assertEquals(1, a.packetsInvalid)
        assertEquals(8L, a.bytesDiscarded)
    }

    @Test
    fun assemblerScrOnlyHeaderValidAndExcludedFromData() {
        val a = UvcFrameAssembler()
        // 8 字节 SCR-only 头（SCR bit + EOF），头内 SCR 6 字节填非零标记以确认不进入数据区。
        val pkt = ByteArray(8 + 2)
        pkt[0] = 8
        pkt[1] = 0x0A // SCR | EOF
        pkt[2] = 0x11
        pkt[3] = 0x22
        pkt[4] = 0x33
        pkt[5] = 0x44
        pkt[6] = 0x55
        pkt[7] = 0x66
        pkt[8] = 7
        pkt[9] = 6
        val out = a.feed(pkt)
        assertArrayEquals(byteArrayOf(7, 6), out)
        assertEquals(1, a.packetsAccepted)
        assertEquals(1, a.framesCompleted)
        assertEquals(0, a.packetsInvalid)
    }

    @Test
    fun assemblerPtsAndScrHeaderTooShortInvalid() {
        val a = UvcFrameAssembler()
        // PTS+SCR 合法最小头长为 12（2 + 4 + 6），11 字节头非法。
        assertNull(a.feed(payload(11, 0x0E, byteArrayOf(1))))
        assertEquals(1, a.packetsInvalid)
        assertEquals(12L, a.bytesDiscarded)
    }

    @Test
    fun assemblerPtsHeaderValidAndExcludedFromData() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(6, 0x06, byteArrayOf(9, 8)))
        assertArrayEquals(byteArrayOf(9, 8), out)
        assertEquals(1, a.packetsAccepted)
    }

    @Test
    fun assemblerScrHeaderValidAndExcludedFromData() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(12, 0x0A, byteArrayOf(7, 6)))
        assertArrayEquals(byteArrayOf(7, 6), out)
        assertEquals(1, a.packetsAccepted)
    }

    @Test
    fun assemblerPtsAndScrTogetherValid() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(12, 0x0E, byteArrayOf(5)))
        assertArrayEquals(byteArrayOf(5), out)
        assertEquals(1, a.packetsAccepted)
    }

    @Test
    fun assemblerEohAndStiBitsDoNotBreakData() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(2, 0x02 or 0x20 or 0x80, byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(4), out)
        assertEquals(1, a.framesCompleted)
    }

    @Test
    fun assemblerFinishTruncatedFrame() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2))))
        a.finish()
        assertEquals(1, a.framesTruncated)
        assertEquals(0, a.framesDropped)
        assertEquals(0, a.framesCompleted)
        assertEquals(2L, a.bytesDiscarded)
    }

    @Test
    fun assemblerFinishInvalidFrameDropped() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x40, byteArrayOf(1))))
        a.finish()
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesTruncated)
    }

    @Test
    fun assemblerFinishWithoutActiveFrameNoCounts() {
        val a = UvcFrameAssembler()
        a.finish()
        assertEquals(0, a.framesTruncated)
        assertEquals(0, a.framesDropped)
        assertEquals(0, a.framesCompleted)
    }

    @Test
    fun assemblerFinishAfterEofNoExtraCounts() {
        val a = UvcFrameAssembler()
        assertNotNull(a.feed(payload(2, 0x02, byteArrayOf(1))))
        a.finish()
        assertEquals(1, a.framesCompleted)
        assertEquals(0, a.framesTruncated)
        assertEquals(0, a.framesDropped)
    }

    @Test
    fun assemblerEofWithEmptyValidFrameCompletes() {
        val a = UvcFrameAssembler()
        val out = a.feed(payload(2, 0x02, ByteArray(0)))
        assertNotNull(out)
        assertEquals(0, out!!.size)
        assertEquals(1, a.framesCompleted)
    }

    @Test
    fun assemblerErrDataBytesCountedDiscarded() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x42, byteArrayOf(1, 2, 3))))
        assertEquals(3L, a.bytesDiscarded)
        assertEquals(1, a.framesDropped)
    }

    @Test
    fun assemblerBadHeaderWithErrInvalidatesCurrentFrame() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2)))) // 有效头起帧，缓冲 2 字节
        // 头长 0x00 非法且带 ERR 位（0x40）：整包 3 字节丢弃，当前帧置无效
        assertNull(a.feed(byteArrayOf(0x00, 0x42, 0xAA.toByte())))
        // EOF 包：当前帧已无效 → 整帧丢弃，不产出
        assertNull(a.feed(payload(2, 0x02, byteArrayOf(3))))
        assertEquals(0, a.framesCompleted)
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesTruncated)
        assertEquals(1, a.packetsInvalid)
        // 坏头包 3 + EOF 包因无效丢弃数据 1 + EOF 丢弃已缓冲 2 = 6
        assertEquals(6L, a.bytesDiscarded)
    }

    @Test
    fun assemblerBadHeaderWithoutErrStillInvalidatesCurrentFrame() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2))))
        // 头长 0xFF 非法、不带 ERR 位：头坏本身也使当前帧无效
        assertNull(a.feed(byteArrayOf(0xFF.toByte(), 0x00, 0xBB.toByte())))
        assertNull(a.feed(payload(2, 0x02, byteArrayOf(3))))
        assertEquals(0, a.framesCompleted)
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesTruncated)
        assertEquals(1, a.packetsInvalid)
        assertEquals(6L, a.bytesDiscarded)
    }

    @Test
    fun assemblerBadHeaderThenNewFidFrameCompletes() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2))))
        assertNull(a.feed(byteArrayOf(0x00, 0x00, 0xAA.toByte())))
        // 新 FID(1)+EOF：上一帧（无效）只记 dropped 不记 truncated，本帧正常完成
        val out = a.feed(payload(2, 0x03, byteArrayOf(7, 8)))
        assertArrayEquals(byteArrayOf(7, 8), out)
        assertEquals(1, a.framesCompleted)
        assertEquals(1, a.framesDropped)
        assertEquals(0, a.framesTruncated)
        assertEquals(1, a.packetsInvalid)
    }

    @Test
    fun assemblerBadHeaderThenEofThenNextFrameCompletes() {
        val a = UvcFrameAssembler()
        assertNull(a.feed(payload(2, 0x00, byteArrayOf(1, 2))))
        assertNull(a.feed(byteArrayOf(0x00, 0x00, 0xAA.toByte())))
        assertNull(a.feed(payload(2, 0x02, byteArrayOf(3))))
        assertEquals(1, a.framesDropped)
        // EOF 之后再来完整帧：正常完成，数据只有下一帧内容
        val out = a.feed(payload(2, 0x02, byteArrayOf(9)))
        assertArrayEquals(byteArrayOf(9), out)
        assertEquals(1, a.framesCompleted)
        assertEquals(1, a.framesDropped)
    }

    /* ------------------------------- JPEG -------------------------------- */

    @Test
    fun isCompleteJpegValidMinimal() {
        assertTrue(
            UvcCaptureRules.isCompleteJpeg(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            ),
        )
    }

    @Test
    fun isCompleteJpegValidWithPayload() {
        assertTrue(
            UvcCaptureRules.isCompleteJpeg(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x11, 0xFF.toByte(), 0xD9.toByte()),
            ),
        )
    }

    @Test
    fun isCompleteJpegStripsTrailingZeros() {
        assertTrue(
            UvcCaptureRules.isCompleteJpeg(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0xFF.toByte(), 0xD9.toByte(), 0x00, 0x00),
            ),
        )
    }

    @Test
    fun isCompleteJpegRejectsMissingEoi() {
        assertFalse(
            UvcCaptureRules.isCompleteJpeg(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x00, 0x00),
            ),
        )
    }

    @Test
    fun isCompleteJpegRejectsTooShort() {
        assertFalse(UvcCaptureRules.isCompleteJpeg(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertFalse(UvcCaptureRules.isCompleteJpeg(ByteArray(0)))
    }

    @Test
    fun isCompleteJpegRejectsWrongSoiOrEoi() {
        assertFalse(
            UvcCaptureRules.isCompleteJpeg(
                byteArrayOf(0x00, 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            ),
        )
        assertFalse(
            UvcCaptureRules.isCompleteJpeg(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD8.toByte()),
            ),
        )
    }

    @Test
    fun isCompleteJpegRejectsAllZeros() {
        assertFalse(UvcCaptureRules.isCompleteJpeg(ByteArray(8)))
    }

    /* ------------------------------ LIMITS ------------------------------- */

    @Test
    fun limitsHasExactlySevenEntries() {
        assertEquals(7, UvcCaptureRules.LIMITS.size)
    }

    @Test
    fun limitsExactContent() {
        assertEquals(
            "仅支持带 bulk IN 端点的 UVC 摄像头；Android UsbDeviceConnection 没有等时（isochronous）传输 API，等时端点设备无法取流（usb_uvc_probe 的 feasibility=isochronous_only）。",
            UvcCaptureRules.LIMITS[0],
        )
        assertEquals(
            "仅支持 MJPEG（formatType 0x06）格式；YUY2/YUV 等未压缩格式、H264/VP8 等格式不支持也不转码，会显式报错。",
            UvcCaptureRules.LIMITS[1],
        )
        assertEquals(
            "采集依赖设备对 VS_PROBE_CONTROL/VS_COMMIT_CONTROL 的兼容性：控制结构按 UVC 1.1 的 34 字节布局收发，不协商 UVC 1.5 扩展字段；协商出的 dwMaxPayloadTransferSize 必须在 512..16384 字节内（Android bulkTransfer 单次上限 16384，本工具按一次 bulk 读等于一个完整 UVC payload 处理、不做跨读取载荷分片重组），超出会在提交前显式拒绝而不是静默截断；部分设备协商后会改写格式/帧（工具会报错而不是继续取流）或直接拒绝。",
            UvcCaptureRules.LIMITS[2],
        )
        assertEquals(
            "不保证帧率、画质、曝光、白平衡、对焦；除标准 GET_DESCRIPTOR（读配置描述符）与 SET_INTERFACE（切换 alternate setting）外，UVC 类请求只发 VS_PROBE_CONTROL/VS_COMMIT_CONTROL 的 GET_CUR/SET_CUR，其余只有 bulk IN 读，不改摄像头其它参数。",
            UvcCaptureRules.LIMITS[3],
        )
        assertEquals(
            "单帧超过 8MB 上限、带 ERR 位、载荷头损坏、未收到 EOF 的残帧都会丢弃并计数，不补齐、不重试。",
            UvcCaptureRules.LIMITS[4],
        )
        assertEquals(
            "首帧可能包含摄像头在提交前已在输出的旧数据；只保留前 frames 帧通过 JPEG SOI/EOI 校验的完整帧，未通过校验的计入 framesDropped 并继续读下一帧直到超时或满额。",
            UvcCaptureRules.LIMITS[5],
        )
        assertEquals(
            "照片保存到相册 Pictures/AndAgentUvc（Android 10+ 无需存储权限，旧系统需存储权限）；采集结束后尽力切回 alternate setting 0 并释放接口，失败不单独上报。",
            UvcCaptureRules.LIMITS[6],
        )
    }

    /* ----------------------------- constants ----------------------------- */

    @Test
    fun protocolConstantsMatchUvcSpec() {
        assertEquals(0x21, UvcCaptureRules.BM_REQUEST_TYPE_SET)
        assertEquals(0xA1, UvcCaptureRules.BM_REQUEST_TYPE_GET)
        assertEquals(0x01, UvcCaptureRules.B_REQUEST_SET_CUR)
        assertEquals(0x81, UvcCaptureRules.B_REQUEST_GET_CUR)
        assertEquals(0x01, UvcCaptureRules.VS_PROBE_CONTROL)
        assertEquals(0x02, UvcCaptureRules.VS_COMMIT_CONTROL)
        assertEquals(34, UvcCaptureRules.STREAMING_CONTROL_SIZE)
        assertEquals(0x06, UvcCaptureRules.FORMAT_TYPE_MJPEG)
        assertEquals(0x0001, UvcCaptureRules.BM_HINT_FRAME_INTERVAL)
    }
}
