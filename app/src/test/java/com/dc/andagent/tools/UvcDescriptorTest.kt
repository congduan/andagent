package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UvcDescriptorTest {

    /* ------------------------------ builders ----------------------------- */

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    private fun le16(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun le32(v: Long): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var p = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, p, part.size)
            p += part.size
        }
        return out
    }

    private fun configHeader(
        total: Int,
        numInterfaces: Int = 1,
        configValue: Int = 1,
        bmAttr: Int = 0x80,
        maxPower: Int = 250,
    ): ByteArray = bytes(
        9, 0x02, total and 0xFF, (total shr 8) and 0xFF,
        numInterfaces, configValue, 0, bmAttr, maxPower,
    )

    private fun buildConfig(
        vararg descs: ByteArray,
        numInterfaces: Int = 1,
        configValue: Int = 1,
        bmAttr: Int = 0x80,
        maxPower: Int = 250,
    ): ByteArray {
        val body = concat(*descs)
        val total = 9 + body.size
        return concat(configHeader(total, numInterfaces, configValue, bmAttr, maxPower), body)
    }

    private fun iface(
        number: Int,
        alt: Int = 0,
        epCount: Int = 0,
        cls: Int = 0x0E,
        sub: Int = 0x01,
        proto: Int = 0,
    ): ByteArray = bytes(9, 0x04, number, alt, epCount, cls, sub, proto, 0)

    private fun endpoint(
        address: Int,
        transferType: Int,
        maxPacket: Int = 512,
        tpm: Int = 0,
        interval: Int = 1,
    ): ByteArray {
        val word = (maxPacket and 0x07FF) or ((tpm and 0x03) shl 11)
        return bytes(7, 0x05, address, transferType and 0x03, word and 0xFF, (word shr 8) and 0xFF, interval)
    }

    private fun csBytes(subtype: Int, payload: ByteArray): ByteArray =
        concat(bytes(3 + payload.size, 0x24, subtype), payload)

    private fun cs(subtype: Int, vararg payload: Int): ByteArray =
        csBytes(subtype, ByteArray(payload.size) { payload[it].toByte() })

    private val GUID_YUY2 = bytes(0x59, 0x55, 0x59, 0x32, 0, 0, 0x10, 0, 0x80, 0, 0, 0xAA, 0, 0x38, 0x9B, 0x71)
    private val GUID_MJPEG = bytes(0x4D, 0x4A, 0x50, 0x47, 0, 0, 0x10, 0, 0x80, 0, 0, 0xAA, 0, 0x38, 0x9B, 0x71)
    private val GUID_H264 = bytes(0x48, 0x32, 0x36, 0x34, 0, 0, 0x10, 0, 0x80, 0, 0, 0xAA, 0, 0x38, 0x9B, 0x71)
    private val GUID_NV12 = bytes(0x4E, 0x56, 0x31, 0x32, 0, 0, 0x10, 0, 0x80, 0, 0, 0xAA, 0, 0x38, 0x9B, 0x71)

    private fun vcHeader(
        bcd: Int = 0x0110,
        total: Int = 100,
        clock: Long = 48_000_000L,
        ifaces: List<Int> = listOf(1),
    ): ByteArray {
        val payload = concat(
            le16(bcd),
            le16(total),
            le32(clock),
            bytes(ifaces.size),
            ByteArray(ifaces.size) { ifaces[it].toByte() },
        )
        return csBytes(0x01, payload)
    }

    private fun inputTerminal(id: Int, type: Int, assoc: Int = 0): ByteArray =
        csBytes(0x02, concat(bytes(id), le16(type), bytes(assoc, 0)))

    private fun cameraTerminal(
        id: Int = 1,
        type: Int = 0x0201,
        assoc: Int = 0,
        focalMin: Int = 0,
        focalMax: Int = 0,
        ocular: Int = 0,
        controlSize: Int = 3,
        controls: List<Int> = listOf(0, 0, 0),
    ): ByteArray {
        val payload = concat(
            bytes(id),
            le16(type),
            bytes(assoc, 0),
            le16(focalMin),
            le16(focalMax),
            le16(ocular),
            bytes(controlSize),
            ByteArray(controls.size) { controls[it].toByte() },
        )
        return csBytes(0x02, payload)
    }

    private fun outputTerminal(id: Int, type: Int, assoc: Int = 0, source: Int = 1): ByteArray =
        csBytes(0x03, concat(bytes(id), le16(type), bytes(assoc, source, 0)))

    private fun selectorUnit(id: Int, pins: List<Int>, iSelector: Int = 0): ByteArray =
        csBytes(0x04, concat(bytes(id, pins.size), ByteArray(pins.size) { pins[it].toByte() }, bytes(iSelector)))

    private fun processingUnit(
        id: Int,
        source: Int,
        multiplier: Int = 0,
        controlSize: Int = 1,
        controls: List<Int> = listOf(0),
        iProcessing: Int = 0,
        videoStandards: Int = 0,
    ): ByteArray = csBytes(
        0x05,
        concat(
            bytes(id, source),
            le16(multiplier),
            bytes(controlSize),
            ByteArray(controls.size) { controls[it].toByte() },
            bytes(iProcessing, videoStandards),
        ),
    )

    private fun extensionUnit(
        id: Int,
        guid: ByteArray,
        pins: List<Int>,
        controlSize: Int = 1,
        controls: List<Int> = listOf(0),
        iExtension: Int = 0,
    ): ByteArray = csBytes(
        0x06,
        concat(
            bytes(id),
            guid,
            bytes(pins.size, pins.size),
            ByteArray(pins.size) { pins[it].toByte() },
            bytes(controlSize),
            ByteArray(controls.size) { controls[it].toByte() },
            bytes(iExtension),
        ),
    )

    private fun vsInputHeader(
        formatCount: Int = 1,
        total: Int = 50,
        epAddr: Int = 0x81,
        bmInfo: Int = 0,
        terminalLink: Int = 1,
        stillMethod: Int = 0,
        trigSupport: Int = 0,
        trigUsage: Int = 0,
        controlSize: Int = 1,
        controls: List<Int> = listOf(0),
    ): ByteArray {
        val payload = concat(
            bytes(formatCount),
            le16(total),
            bytes(epAddr, bmInfo, terminalLink, stillMethod, trigSupport, trigUsage, controlSize),
            ByteArray(controls.size) { controls[it].toByte() },
        )
        return csBytes(0x01, payload)
    }

    private fun formatUncompressed(
        formatIndex: Int,
        numFrames: Int,
        guid: ByteArray,
        bpp: Int,
        defaultFrame: Int = 1,
    ): ByteArray = csBytes(
        0x04,
        concat(
            bytes(formatIndex, numFrames),
            guid,
            bytes(bpp, defaultFrame, 0, 0, 0, 0),
        ),
    )

    private fun formatMjpeg(formatIndex: Int, numFrames: Int, defaultFrame: Int = 1): ByteArray = csBytes(
        0x06,
        bytes(formatIndex, numFrames, 0, defaultFrame, 0, 0, 0, 0),
    )

    private fun formatMpeg2ts(
        formatIndex: Int,
        dataOffset: Int = 0,
        packetLength: Int = 0,
        strideLength: Int = 0,
        guid: ByteArray = GUID_YUY2,
    ): ByteArray = csBytes(
        0x0A,
        concat(bytes(formatIndex, dataOffset, packetLength, strideLength), guid),
    )

    private fun formatDv(formatIndex: Int, maxBuffer: Long = 144000L): ByteArray =
        csBytes(0x0C, concat(bytes(formatIndex), le32(maxBuffer), bytes(0x0C)))

    private fun formatFrameBased(
        formatIndex: Int,
        numFrames: Int,
        guid: ByteArray,
        bpp: Int,
        defaultFrame: Int = 1,
        variableSize: Int = 0,
    ): ByteArray = csBytes(
        0x10,
        concat(
            bytes(formatIndex, numFrames),
            guid,
            bytes(bpp, defaultFrame, 0, 0, 0, 0, variableSize),
        ),
    )

    private fun formatStreamBased(
        formatIndex: Int,
        guid: ByteArray,
        packetLength: Long,
    ): ByteArray = csBytes(0x12, concat(bytes(formatIndex), guid, le32(packetLength)))

    private fun frameDiscrete(
        subtype: Int = 0x05,
        frameIndex: Int = 1,
        caps: Int = 0,
        width: Int = 640,
        height: Int = 480,
        minBitrate: Long = 10_000_000L,
        maxBitrate: Long = 20_000_000L,
        maxFrameBytes: Long = 614400L,
        defaultInterval: Long = 333333L,
        intervals: List<Long> = listOf(333333L),
        declaredCount: Int = intervals.size,
    ): ByteArray {
        val payload = concat(
            bytes(frameIndex, caps),
            le16(width),
            le16(height),
            le32(minBitrate),
            le32(maxBitrate),
            le32(maxFrameBytes),
            le32(defaultInterval),
            bytes(declaredCount),
            concat(*intervals.map { le32(it) }.toTypedArray()),
        )
        return csBytes(subtype, payload)
    }

    private fun frameContinuous(
        subtype: Int = 0x05,
        frameIndex: Int = 1,
        caps: Int = 0,
        width: Int = 640,
        height: Int = 480,
        minBitrate: Long = 10_000_000L,
        maxBitrate: Long = 20_000_000L,
        maxFrameBytes: Long = 614400L,
        defaultInterval: Long = 400000L,
        minInterval: Long = 333333L,
        maxInterval: Long = 1_000_000L,
        step: Long = 33333L,
    ): ByteArray {
        val payload = concat(
            bytes(frameIndex, caps),
            le16(width),
            le16(height),
            le32(minBitrate),
            le32(maxBitrate),
            le32(maxFrameBytes),
            le32(defaultInterval),
            bytes(0),
            le32(minInterval),
            le32(maxInterval),
            le32(step),
        )
        return csBytes(subtype, payload)
    }

    private fun frameBasedFrameDiscrete(
        frameIndex: Int = 1,
        caps: Int = 0,
        width: Int = 640,
        height: Int = 480,
        minBitrate: Long = 10_000_000L,
        maxBitrate: Long = 20_000_000L,
        defaultInterval: Long = 333333L,
        bytesPerLine: Long = 1280L,
        intervals: List<Long> = listOf(333333L),
        declaredCount: Int = intervals.size,
    ): ByteArray {
        val payload = concat(
            bytes(frameIndex, caps),
            le16(width),
            le16(height),
            le32(minBitrate),
            le32(maxBitrate),
            le32(defaultInterval),
            bytes(declaredCount),
            le32(bytesPerLine),
            concat(*intervals.map { le32(it) }.toTypedArray()),
        )
        return csBytes(0x11, payload)
    }

    private fun frameBasedFrameContinuous(
        frameIndex: Int = 1,
        caps: Int = 0,
        width: Int = 640,
        height: Int = 480,
        minBitrate: Long = 10_000_000L,
        maxBitrate: Long = 20_000_000L,
        defaultInterval: Long = 400000L,
        bytesPerLine: Long = 1280L,
        minInterval: Long = 333333L,
        maxInterval: Long = 1_000_000L,
        step: Long = 33333L,
    ): ByteArray {
        val payload = concat(
            bytes(frameIndex, caps),
            le16(width),
            le16(height),
            le32(minBitrate),
            le32(maxBitrate),
            le32(defaultInterval),
            bytes(0),
            le32(bytesPerLine),
            le32(minInterval),
            le32(maxInterval),
            le32(step),
        )
        return csBytes(0x11, payload)
    }

    private fun colorMatching(primaries: Int, transfer: Int = 1, matrix: Int = 1): ByteArray =
        csBytes(0x0D, bytes(primaries, transfer, matrix))

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*pairs))

    private fun reportOf(bytes: ByteArray): UvcReport {
        val parsed = UvcDescriptor.parse(bytes)
        assertTrue("parse failed: ${parsed.error}", parsed.ok)
        assertNotNull(parsed.report)
        return parsed.report!!
    }

    private fun vcConfig(vararg vcDescs: ByteArray): ByteArray =
        buildConfig(iface(0, 0, 0, 0x0E, 0x01), *vcDescs)

    private fun vsConfig(vararg vsDescs: ByteArray, ep: ByteArray? = null): ByteArray {
        val list = ArrayList<ByteArray>()
        list.add(iface(1, 0, if (ep != null) 1 else 0, 0x0E, 0x02))
        list.addAll(vsDescs)
        if (ep != null) list.add(ep)
        return buildConfig(*list.toTypedArray())
    }

    /* --------------------------- 1. config header ------------------------ */

    @Test
    fun configBasicFields() {
        val bytes = concat(configHeader(9, numInterfaces = 3, configValue = 2, maxPower = 250))
        val r = reportOf(bytes)
        assertEquals(3, r.numInterfaces)
        assertEquals(2, r.configValue)
        assertEquals(500, r.maxPowerMa)
    }

    @Test
    fun configSelfPoweredBit6() {
        val r = reportOf(configHeader(9, bmAttr = 0x40))
        assertTrue(r.selfPowered)
        assertFalse(r.remoteWakeup)
    }

    @Test
    fun configRemoteWakeupBit5() {
        val r = reportOf(configHeader(9, bmAttr = 0x20))
        assertFalse(r.selfPowered)
        assertTrue(r.remoteWakeup)
    }

    @Test
    fun configOnlyBit7BothFalse() {
        val r = reportOf(configHeader(9, bmAttr = 0x80))
        assertFalse(r.selfPowered)
        assertFalse(r.remoteWakeup)
    }

    @Test
    fun configBothPowerBits() {
        val r = reportOf(configHeader(9, bmAttr = 0x60))
        assertTrue(r.selfPowered)
        assertTrue(r.remoteWakeup)
    }

    @Test
    fun configMaxPowerDoubling() {
        assertEquals(100, reportOf(configHeader(9, maxPower = 50)).maxPowerMa)
        assertEquals(0, reportOf(configHeader(9, maxPower = 0)).maxPowerMa)
    }

    /* ------------------------ 2. interface / endpoint -------------------- */

    @Test
    fun endpointIsoInMaxPacketAndTpmCode() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x81, 1, maxPacket = 0x400, tpm = 2, interval = 1),
        )
        val ep = reportOf(cfg).interfaces[0].endpoints[0]
        assertEquals(1024, ep.maxPacketSize)
        assertEquals(2, ep.transactionsPerMicroframeCode)
        assertEquals("isochronous", ep.transferTypeName)
        assertTrue(ep.directionIn)
    }

    @Test
    fun endpointBulkIn() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x82, 2, maxPacket = 512),
        )
        val ep = reportOf(cfg).interfaces[0].endpoints[0]
        assertTrue(ep.directionIn)
        assertEquals(2, ep.endpointNumber)
        assertEquals(2, ep.transferType)
        assertEquals("bulk", ep.transferTypeName)
    }

    @Test
    fun endpointBulkOut() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x02, 2, maxPacket = 512),
        )
        val ep = reportOf(cfg).interfaces[0].endpoints[0]
        assertFalse(ep.directionIn)
        assertEquals(2, ep.endpointNumber)
        assertEquals("bulk", ep.transferTypeName)
    }

    @Test
    fun endpointInterrupt() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x83, 3, maxPacket = 16, interval = 10),
        )
        val ep = reportOf(cfg).interfaces[0].endpoints[0]
        assertEquals("interrupt", ep.transferTypeName)
        assertEquals(16, ep.maxPacketSize)
        assertEquals(10, ep.interval)
    }

    @Test
    fun endpointControl() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x80, 0),
        )
        val ep = reportOf(cfg).interfaces[0].endpoints[0]
        assertEquals("control", ep.transferTypeName)
    }

    @Test
    fun endpointNumberMasking() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x8F, 2),
        )
        val ep = reportOf(cfg).interfaces[0].endpoints[0]
        assertTrue(ep.directionIn)
        assertEquals(15, ep.endpointNumber)
    }

    @Test
    fun multipleAltSettingsRetained() {
        val cfg = buildConfig(
            iface(1, 0, 0, 0x0E, 0x02),
            iface(1, 1, 1, 0x0E, 0x02),
            iface(1, 2, 0, 0x0E, 0x02),
        )
        val ifaces = reportOf(cfg).interfaces
        assertEquals(3, ifaces.size)
        assertEquals(listOf(0, 1, 2), ifaces.map { it.altSetting })
    }

    @Test
    fun interfaceClassNameVideo() {
        val cfg = buildConfig(iface(1, 0, 0, 0x0E, 0x01))
        val i = reportOf(cfg).interfaces[0]
        assertEquals("video", i.className)
        assertEquals(0x0E, i.interfaceClass)
    }

    @Test
    fun interfaceClassNameOtherUppercaseHex() {
        val cfg = buildConfig(iface(2, 0, 0, 0xFF, 0x00, 0x00))
        val i = reportOf(cfg).interfaces[0]
        assertEquals("class_0xFF", i.className)
    }

    @Test
    fun interfaceBasicFields() {
        val cfg = buildConfig(iface(3, alt = 1, epCount = 2, cls = 0x0E, sub = 0x02, proto = 0x05))
        val i = reportOf(cfg).interfaces[0]
        assertEquals(3, i.number)
        assertEquals(1, i.altSetting)
        assertEquals(2, i.endpointCount)
        assertEquals(0x0E, i.interfaceClass)
        assertEquals(0x02, i.interfaceSubclass)
        assertEquals(0x05, i.interfaceProtocol)
    }

    @Test
    fun endpointAttachesToCurrentInterface() {
        val cfg = buildConfig(
            iface(0, 0, 1, 0x0E, 0x01),
            endpoint(0x81, 1),
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x82, 2),
        )
        val ifaces = reportOf(cfg).interfaces
        assertEquals(1, ifaces[0].endpoints.size)
        assertEquals(0x81, ifaces[0].endpoints[0].address)
        assertEquals(1, ifaces[1].endpoints.size)
        assertEquals(0x82, ifaces[1].endpoints[0].address)
    }

    /* ------------------------- 3. VC descriptors ------------------------- */

    @Test
    fun vcHeaderBcd0110() {
        val r = reportOf(vcConfig(vcHeader(bcd = 0x0110)))
        assertEquals("1.10", r.control!!.header!!.bcdUvcText)
        assertEquals(0x0110, r.control!!.header!!.bcdUvc)
    }

    @Test
    fun vcHeaderBcd0100() {
        val r = reportOf(vcConfig(vcHeader(bcd = 0x0100)))
        assertEquals("1.00", r.control!!.header!!.bcdUvcText)
    }

    @Test
    fun vcHeaderClockFrequency() {
        val r = reportOf(vcConfig(vcHeader(clock = 48_000_000L)))
        assertEquals(48_000_000L, r.control!!.header!!.clockFrequencyHz)
    }

    @Test
    fun vcHeaderInterfacesInCollection() {
        val r = reportOf(vcConfig(vcHeader(ifaces = listOf(1, 2))))
        assertEquals(listOf(1, 2), r.control!!.header!!.interfacesInCollection)
    }

    @Test
    fun vcHeaderTotalLength() {
        val r = reportOf(vcConfig(vcHeader(total = 0x0047)))
        assertEquals(0x0047, r.control!!.header!!.totalLength)
    }

    @Test
    fun vcHeaderZeroInterfaces() {
        val r = reportOf(vcConfig(vcHeader(ifaces = emptyList())))
        assertTrue(r.control!!.header!!.interfacesInCollection.isEmpty())
    }

    @Test
    fun cameraTerminalFocalFields() {
        val t = reportOf(vcConfig(cameraTerminal(focalMin = 300, focalMax = 1000, ocular = 500)))
            .control!!.terminals[0]
        assertEquals(300, t.focalMin)
        assertEquals(1000, t.focalMax)
        assertEquals(500, t.ocular)
        assertEquals("camera", t.kind)
        assertEquals("camera", t.terminalTypeName)
        assertEquals(0x0201, t.terminalType)
    }

    @Test
    fun cameraTerminalControlBitsOrdered() {
        // bit0 + bit3 in byte0 (0x09), bit14 in byte1 (0x40)
        val t = reportOf(
            vcConfig(cameraTerminal(controlSize = 3, controls = listOf(0x09, 0x40, 0x00))),
        ).control!!.terminals[0]
        assertEquals(
            listOf("Scanning Mode", "Exposure Time (Absolute)", "Roll (Relative)"),
            t.controlBits,
        )
    }

    @Test
    fun cameraTerminalControlBitsLittleEndian() {
        // bit8 = byte1 bit0 -> Iris (Relative)
        val t = reportOf(
            vcConfig(cameraTerminal(controlSize = 2, controls = listOf(0x00, 0x01))),
        ).control!!.terminals[0]
        assertEquals(listOf("Iris (Relative)"), t.controlBits)
    }

    @Test
    fun cameraTerminalBit17IsFocusAutoAndBit16Reserved() {
        val t = reportOf(
            vcConfig(cameraTerminal(controlSize = 3, controls = listOf(0x01, 0x00, 0x03))),
        ).control!!.terminals[0]
        assertEquals(listOf("Scanning Mode", "Focus, Auto"), t.controlBits)
    }

    @Test
    fun cameraTerminalControlSizeCappedAt3Bytes() {
        val r = reportOf(
            vcConfig(cameraTerminal(controlSize = 5, controls = listOf(0x01, 0x00, 0x00, 0x01, 0x00))),
        )
        val t = r.control!!.terminals[0]
        assertEquals(listOf("Scanning Mode"), t.controlBits)
        assertTrue(r.warnings.contains("VC camera terminal bmControls larger than 3 bytes; extra bytes ignored"))
    }

    @Test
    fun nonCameraInputTerminalHasNoLensFields() {
        val t = reportOf(vcConfig(inputTerminal(1, 0x0202, assoc = 2))).control!!.terminals[0]
        assertEquals("media_transport", t.terminalTypeName)
        assertEquals("input", t.kind)
        assertNull(t.focalMin)
        assertNull(t.focalMax)
        assertNull(t.ocular)
        assertTrue(t.controlBits.isEmpty())
        assertEquals(2, t.assocId)
    }

    @Test
    fun inputTerminalVendorSpecificName() {
        val t = reportOf(vcConfig(inputTerminal(1, 0x0200))).control!!.terminals[0]
        assertEquals("input_vendor_specific", t.terminalTypeName)
        assertEquals("input", t.kind)
    }

    @Test
    fun inputTerminalUnknownType() {
        val t = reportOf(vcConfig(inputTerminal(1, 0x0204))).control!!.terminals[0]
        assertEquals("type_0x0204", t.terminalTypeName)
    }

    @Test
    fun outputTerminalUsbStreaming() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0101, assoc = 0, source = 1))).control!!.terminals[0]
        assertEquals("output", t.kind)
        assertEquals("usb_streaming", t.terminalTypeName)
        assertEquals(1, t.sourceId)
    }

    @Test
    fun outputTerminalUsbVendorSpecific() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0100, source = 5))).control!!.terminals[0]
        assertEquals("usb_vendor_specific", t.terminalTypeName)
        assertEquals(5, t.sourceId)
    }

    @Test
    fun outputTerminalUnknownType0102() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0102))).control!!.terminals[0]
        assertEquals("type_0x0102", t.terminalTypeName)
    }

    @Test
    fun outputTerminalDisplayName() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0301))).control!!.terminals[0]
        assertEquals("display", t.terminalTypeName)
    }

    @Test
    fun outputTerminalVendorSpecificName() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0300))).control!!.terminals[0]
        assertEquals("output_vendor_specific", t.terminalTypeName)
    }

    @Test
    fun outputTerminalMediaTransportOutputName() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0302))).control!!.terminals[0]
        assertEquals("media_transport_output", t.terminalTypeName)
    }

    @Test
    fun outputTerminalUnknownType() {
        val t = reportOf(vcConfig(outputTerminal(2, 0x0103))).control!!.terminals[0]
        assertEquals("type_0x0103", t.terminalTypeName)
    }

    @Test
    fun selectorUnitPins() {
        val u = reportOf(vcConfig(selectorUnit(3, listOf(1, 2, 4)))).control!!.units[0]
        assertEquals("selector", u.kind)
        assertEquals(3, u.id)
        assertEquals(listOf(1, 2, 4), u.sourceIds)
        assertTrue(u.controlBits.isEmpty())
        assertNull(u.multiplier)
        assertNull(u.guid)
    }

    @Test
    fun processingUnitMultiplierControlsAndStandards() {
        val u = reportOf(
            vcConfig(processingUnit(4, 1, multiplier = 32, controlSize = 1, controls = listOf(0x41), videoStandards = 2)),
        ).control!!.units[0]
        assertEquals("processing", u.kind)
        assertEquals(4, u.id)
        assertEquals(listOf(1), u.sourceIds)
        assertEquals(32, u.multiplier)
        assertEquals(listOf("Brightness", "White Balance Temperature"), u.controlBits)
        assertEquals(2, u.videoStandards)
    }

    @Test
    fun processingUnitMultiByteControls() {
        // bit17 = byte2 bit1 -> Analog Video Lock Status
        val u = reportOf(
            vcConfig(processingUnit(4, 1, controlSize = 3, controls = listOf(0x00, 0x00, 0x02))),
        ).control!!.units[0]
        assertEquals(listOf("Analog Video Lock Status"), u.controlBits)
    }

    @Test
    fun extensionUnitGuidPinsAndBitIndexes() {
        val u = reportOf(
            vcConfig(extensionUnit(5, GUID_MJPEG, listOf(1, 2), controlSize = 1, controls = listOf(0x05))),
        ).control!!.units[0]
        assertEquals("extension", u.kind)
        assertEquals(5, u.id)
        assertEquals(listOf(1, 2), u.sourceIds)
        assertEquals("47504A4D-0000-0010-8000-00AA00389B71", u.guid)
        assertEquals(listOf(0, 2), u.controlBitIndexes)
        assertEquals(listOf("bit0", "bit2"), u.controlBits)
    }

    @Test
    fun extensionUnitMultiByteBitIndexes() {
        val u = reportOf(
            vcConfig(extensionUnit(5, GUID_H264, listOf(1), controlSize = 2, controls = listOf(0x80, 0x01))),
        ).control!!.units[0]
        assertEquals(listOf(7, 8), u.controlBitIndexes)
    }

    @Test
    fun vcUnknownSubtypeWarning() {
        val r = reportOf(vcConfig(csBytes(0x77, bytes(1))))
        assertTrue(r.warnings.contains("unknown CS subtype 0x77"))
    }

    @Test
    fun vcHeaderTooShortWarningAndContinue() {
        val r = reportOf(vcConfig(csBytes(0x01, bytes(1)), cameraTerminal()))
        assertTrue(r.warnings.contains("VC header too short"))
        assertNull(r.control!!.header)
        assertEquals(1, r.control!!.terminals.size)
    }

    @Test
    fun vcCameraTerminalTooShortWarnsAndSkips() {
        val shortCamera = csBytes(0x02, concat(bytes(1), le16(0x0201), bytes(0, 0)))
        val r = reportOf(vcConfig(shortCamera))
        assertTrue(r.warnings.contains("VC camera terminal too short"))
        assertNull(r.control)
    }

    @Test
    fun vcMultipleTerminalsAndUnitsOrder() {
        val r = reportOf(
            vcConfig(
                cameraTerminal(),
                inputTerminal(2, 0x0202),
                outputTerminal(3, 0x0101, source = 1),
                selectorUnit(4, listOf(1, 2)),
                processingUnit(5, 4),
                extensionUnit(6, GUID_YUY2, listOf(5)),
            ),
        )
        assertEquals(3, r.control!!.terminals.size)
        assertEquals(3, r.control!!.units.size)
        assertEquals(listOf("camera", "input", "output"), r.control!!.terminals.map { it.kind })
        assertEquals(listOf("selector", "processing", "extension"), r.control!!.units.map { it.kind })
    }

    @Test
    fun cameraAndProcessingControlAggregatesDedup() {
        val r = reportOf(
            vcConfig(
                cameraTerminal(controls = listOf(0x01, 0x00, 0x00)),
                cameraTerminal(controls = listOf(0x03, 0x00, 0x00)),
                processingUnit(5, 1, controls = listOf(0x01)),
                processingUnit(6, 1, controls = listOf(0x03)),
            ),
        )
        assertEquals(listOf("Scanning Mode", "Auto-Exposure Mode"), r.cameraControls)
        assertEquals(listOf("Brightness", "Contrast"), r.processingControls)
    }

    /* ------------------------- 4. VS descriptors ------------------------- */

    @Test
    fun vsInputHeaderFields() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(
                    formatCount = 2,
                    total = 123,
                    epAddr = 0x81,
                    bmInfo = 1,
                    terminalLink = 5,
                    stillMethod = 2,
                    trigSupport = 1,
                    trigUsage = 1,
                    controlSize = 1,
                    controls = listOf(0, 0),
                ),
                ep = endpoint(0x81, 1),
            ),
        )
        val s = r.streaming[0]
        assertEquals(1, s.interfaceNumber)
        assertEquals(0, s.altSetting)
        assertEquals("0x81", s.endpointAddress)
        assertEquals(1, s.bmInfo)
        assertEquals(5, s.terminalLink)
        assertEquals(2, s.stillCaptureMethod)
        assertEquals(1, s.triggerSupport)
        assertEquals(1, s.triggerUsage)
        assertEquals(2, s.formatCount)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun vsInputHeaderTruncatedLength12Warns() {
        val truncated = csBytes(0x01, concat(bytes(1), le16(50), bytes(0x81, 0, 1, 0, 0, 0)))
        val r = reportOf(vsConfig(truncated))
        assertTrue(r.warnings.contains("VS input header too short"))
    }

    @Test
    fun vsInputHeaderControlsExceedLengthForLength15() {
        val header = vsInputHeader(formatCount = 2, controlSize = 2, controls = listOf(0, 0))
        assertEquals(15, header[0].toInt() and 0xFF)
        val r = reportOf(vsConfig(header))
        assertTrue(r.warnings.contains("VS input header controls exceed length"))
    }

    @Test
    fun vsInputHeaderRealLsusbLayout() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(
                    formatCount = 2,
                    total = 485,
                    epAddr = 0x84,
                    bmInfo = 0,
                    terminalLink = 4,
                    stillMethod = 2,
                    trigSupport = 0,
                    trigUsage = 0,
                    controlSize = 1,
                    controls = listOf(3, 3),
                ),
                ep = endpoint(0x84, 1),
            ),
        )
        val s = r.streaming[0]
        assertEquals("0x84", s.endpointAddress)
        assertEquals(0, s.bmInfo)
        assertEquals(4, s.terminalLink)
        assertEquals(2, s.stillCaptureMethod)
        assertEquals(0, s.triggerSupport)
        assertEquals(0, s.triggerUsage)
        assertEquals(2, s.formatCount)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun resolveStreamingEndpointDoesNotBorrowAcrossInterfaces() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x81, 1),
            iface(2, 0, 0, 0x0E, 0x02),
            vsInputHeader(formatCount = 1, epAddr = 0x81, controls = listOf(0)),
        )
        val r = reportOf(cfg)
        assertEquals(1, r.streaming.size)
        assertEquals(2, r.streaming[0].interfaceNumber)
        assertEquals("unknown", r.streaming[0].endpointTransferType)
        assertTrue(r.warnings.contains("streaming endpoint not found for interface 2"))
    }

    @Test
    fun resolveStreamingEndpointMatchesAltSettingSameInterface() {
        val cfg = buildConfig(
            iface(1, 0, 0, 0x0E, 0x02),
            vsInputHeader(formatCount = 1, epAddr = 0x82, controls = listOf(0)),
            iface(1, 1, 1, 0x0E, 0x02),
            endpoint(0x82, 2),
        )
        val r = reportOf(cfg)
        assertEquals(1, r.streaming.size)
        assertEquals(1, r.streaming[0].interfaceNumber)
        assertEquals("0x82", r.streaming[0].endpointAddress)
        assertEquals("bulk", r.streaming[0].endpointTransferType)
    }

    @Test
    fun vsInputHeaderEndpointAddressHex() {
        val r = reportOf(vsConfig(vsInputHeader(epAddr = 0x8A)))
        assertEquals("0x8A", r.streaming[0].endpointAddress)
    }

    @Test
    fun vsInputHeaderControlsExceedLengthWarning() {
        val r = reportOf(
            vsConfig(vsInputHeader(formatCount = 2, controlSize = 2, controls = emptyList())),
        )
        assertTrue(r.warnings.contains("VS input header controls exceed length"))
    }

    @Test
    fun vsUncompressedYuy2() {
        val r = reportOf(vsConfig(vsInputHeader(), formatUncompressed(1, 1, GUID_YUY2, 16)))
        val f = r.streaming[0].formats[0]
        assertEquals(1, f.formatIndex)
        assertEquals(0x04, f.formatType)
        assertEquals("YUY2", f.formatName)
        assertEquals("32595559-0000-0010-8000-00AA00389B71", f.guid)
        assertEquals(16, f.bitsPerPixel)
        assertNull(f.colorPrimaries)
    }

    @Test
    fun vsUncompressedNv12() {
        val r = reportOf(vsConfig(vsInputHeader(), formatUncompressed(1, 1, GUID_NV12, 12)))
        assertEquals("NV12", r.streaming[0].formats[0].formatName)
        assertEquals(12, r.streaming[0].formats[0].bitsPerPixel)
    }

    @Test
    fun vsUncompressedUnknownGuidKept() {
        val custom = bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 9, 10, 11, 12, 13, 14, 15, 16)
        val r = reportOf(vsConfig(vsInputHeader(), formatUncompressed(1, 1, custom, 24)))
        val f = r.streaming[0].formats[0]
        assertEquals("unknown", f.formatName)
        assertEquals("44332211-6655-8877-090A-0B0C0D0E0F10", f.guid)
        assertEquals(24, f.bitsPerPixel)
    }

    @Test
    fun vsFormatMjpeg() {
        val r = reportOf(vsConfig(vsInputHeader(), formatMjpeg(1, 2)))
        val f = r.streaming[0].formats[0]
        assertEquals(0x06, f.formatType)
        assertEquals("MJPEG", f.formatName)
        assertNull(f.guid)
        assertNull(f.bitsPerPixel)
    }

    @Test
    fun vsFormatH264SubtypesIgnored() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                csBytes(0x13, bytes(1, 2, 3)),
                csBytes(0x14, bytes(1, 2, 3)),
            ),
        )
        assertTrue(r.streaming[0].formats.isEmpty())
        assertTrue(r.warnings.contains("ignored VS subtype 0x13"))
        assertTrue(r.warnings.contains("ignored VS subtype 0x14"))
    }

    @Test
    fun vsFormatMpeg2ts() {
        // 偏移 7 的 GUID 是 guidStrideFormat（stride 数据格式），即使内容等于 YUY2 也不能影响 formatName。
        val desc = formatMpeg2ts(
            formatIndex = 3,
            dataOffset = 4,
            packetLength = 188,
            strideLength = 196,
            guid = GUID_YUY2,
        )
        assertEquals(23, desc[0].toInt() and 0xFF)
        val r = reportOf(vsConfig(vsInputHeader(), desc))
        val f = r.streaming[0].formats[0]
        assertEquals(0x0A, f.formatType)
        assertEquals("MPEG2TS", f.formatName)
        assertEquals("32595559-0000-0010-8000-00AA00389B71", f.guid)
        assertEquals(3, f.formatIndex)
        assertEquals(4, f.dataOffset)
        assertEquals(188L, f.packetLength)
        assertEquals(196, f.strideLength)
        assertTrue(f.frames.isEmpty())
    }

    @Test
    fun vsFormatMpeg2tsUnknownGuidKeepsMpeg2tsNameAndRawGuid() {
        val custom = bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 9, 10, 11, 12, 13, 14, 15, 16)
        val r = reportOf(vsConfig(vsInputHeader(), formatMpeg2ts(1, guid = custom)))
        val f = r.streaming[0].formats[0]
        assertEquals(0x0A, f.formatType)
        assertEquals("MPEG2TS", f.formatName)
        assertEquals("44332211-6655-8877-090A-0B0C0D0E0F10", f.guid)
    }

    @Test
    fun vsFormatMpeg2tsTruncatedLengthsWarnAndNoFormat() {
        for (cut in listOf(5, 7, 22)) {
            val short = formatMpeg2ts(1).copyOf(cut).also { it[0] = cut.toByte() }
            val r = reportOf(vsConfig(vsInputHeader(), short))
            assertTrue(r.warnings.contains("VS format mpeg2ts too short"))
            assertTrue(r.streaming[0].formats.isEmpty())
        }
    }

    @Test
    fun vsFormatDv() {
        val r = reportOf(vsConfig(vsInputHeader(), formatDv(1)))
        val f = r.streaming[0].formats[0]
        assertEquals(0x0C, f.formatType)
        assertEquals("DV", f.formatName)
        assertTrue(f.frames.isEmpty())
    }

    @Test
    fun vsFormatFrameBasedKnownGuid() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatFrameBased(1, 1, GUID_H264, 0, defaultFrame = 2, variableSize = 1),
            ),
        )
        val f = r.streaming[0].formats[0]
        assertEquals(0x10, f.formatType)
        assertEquals("H264", f.formatName)
        assertEquals("34363248-0000-0010-8000-00AA00389B71", f.guid)
        assertEquals(0, f.bitsPerPixel)
        assertEquals(1, f.variableSize)
        assertEquals(1, f.formatIndex)
    }

    @Test
    fun vsFormatFrameBasedUnknownGuidUsesFrameBasedName() {
        val custom = bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 9, 10, 11, 12, 13, 14, 15, 16)
        val r = reportOf(vsConfig(vsInputHeader(), formatFrameBased(1, 1, custom, 24, variableSize = 1)))
        val f = r.streaming[0].formats[0]
        assertEquals(0x10, f.formatType)
        assertEquals("frame_based", f.formatName)
        assertEquals("44332211-6655-8877-090A-0B0C0D0E0F10", f.guid)
        assertEquals(24, f.bitsPerPixel)
        assertEquals(1, f.variableSize)
    }

    @Test
    fun vsFormatStreamBased() {
        val r = reportOf(vsConfig(vsInputHeader(), formatStreamBased(1, GUID_YUY2, 188L)))
        val f = r.streaming[0].formats[0]
        assertEquals(0x12, f.formatType)
        assertEquals("stream_based", f.formatName)
        assertEquals("32595559-0000-0010-8000-00AA00389B71", f.guid)
        assertEquals(188L, f.packetLength)
        assertTrue(f.frames.isEmpty())
    }

    @Test
    fun vsFormatStreamBasedGuidOnlyAtOffset4Regression() {
        val desc = csBytes(
            0x12,
            bytes(
                0x01, 0x00, 0x59, 0x55, 0x59, 0x32, 0x00, 0x00, 0x10, 0x00, 0x80,
                0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71, 0x00, 0x00, 0x00,
            ),
        )
        assertEquals(24, desc[0].toInt() and 0xFF)
        val r = reportOf(vsConfig(vsInputHeader(), desc))
        val f = r.streaming[0].formats[0]
        assertEquals("59555900-0032-1000-0080-0000AA00389B", f.guid)
        assertEquals("stream_based", f.formatName)
        assertEquals(113L, f.packetLength)
    }

    @Test
    fun vsTruncatedFormatClearsCurrentFormatAndLaterDescriptorsDoNotAttach() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatMjpeg(1, 1),
                csBytes(0x06, bytes(2, 0)),
                frameDiscrete(subtype = 0x07),
                csBytes(0x0D, bytes(2, 4, 5)),
            ),
        )
        val f = r.streaming[0].formats[0]
        assertTrue(f.frames.isEmpty())
        assertNull(f.colorPrimaries)
        assertNull(f.transferCharacteristics)
        assertNull(f.matrixCoefficients)
        assertTrue(r.warnings.contains("VS format mjpeg too short"))
        assertTrue(r.warnings.contains("VS frame subtype 0x07 without matching format"))
    }

    @Test
    fun vsUnsupportedFormatSubtypeClearsCurrentFormatAndLaterDescriptorsDoNotAttach() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatMjpeg(1, 1),
                csBytes(0x13, bytes(1, 2, 3)),
                frameDiscrete(subtype = 0x07),
                colorMatching(primaries = 1, transfer = 2, matrix = 3),
            ),
        )
        val f = r.streaming[0].formats[0]
        assertTrue(f.frames.isEmpty())
        assertNull(f.colorPrimaries)
        assertTrue(r.warnings.contains("ignored VS subtype 0x13"))
        assertTrue(r.warnings.contains("VS frame subtype 0x07 without matching format"))
    }

    @Test
    fun vsColorMatchingAttachesToCurrentFormat() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatUncompressed(1, 1, GUID_YUY2, 16),
                colorMatching(primaries = 1, transfer = 2, matrix = 3),
                formatMjpeg(2, 1),
                colorMatching(primaries = 2, transfer = 4, matrix = 5),
            ),
        )
        val formats = r.streaming[0].formats
        assertEquals(1, formats[0].colorPrimaries)
        assertEquals(2, formats[0].transferCharacteristics)
        assertEquals(3, formats[0].matrixCoefficients)
        assertEquals(2, formats[1].colorPrimaries)
        assertEquals(4, formats[1].transferCharacteristics)
        assertEquals(5, formats[1].matrixCoefficients)
    }

    @Test
    fun vsColorMatchingWithoutFormatIgnored() {
        val r = reportOf(vsConfig(vsInputHeader(), colorMatching(1), ep = endpoint(0x81, 1)))
        assertTrue(r.streaming[0].formats.isEmpty())
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun vsFrameDiscreteFpsList() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatUncompressed(1, 1, GUID_YUY2, 16),
                frameDiscrete(
                    intervals = listOf(333333L, 400000L, 666666L),
                    defaultInterval = 333333L,
                ),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertFalse(fr.continuous)
        assertEquals(listOf(30.0, 25.0, 15.0), fr.fpsList)
        assertEquals(15.0, fr.minFps ?: -1.0, 0.001)
        assertEquals(30.0, fr.maxFps ?: -1.0, 0.001)
        assertEquals(30.0, fr.defaultFps ?: -1.0, 0.001)
    }

    @Test
    fun vsFrameDiscreteDefaultFpsIndependent() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatMjpeg(1, 1),
                frameDiscrete(
                    subtype = 0x07,
                    intervals = listOf(333333L, 400000L),
                    defaultInterval = 400000L,
                ),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertEquals(25.0, fr.defaultFps ?: -1.0, 0.001)
    }

    @Test
    fun vsFrameContinuousFps() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatUncompressed(1, 1, GUID_YUY2, 16),
                frameContinuous(
                    defaultInterval = 400000L,
                    minInterval = 333333L,
                    maxInterval = 1_000_000L,
                ),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertTrue(fr.continuous)
        assertTrue(fr.fpsList.isEmpty())
        assertEquals(30.0, fr.maxFps ?: -1.0, 0.001)
        assertEquals(10.0, fr.minFps ?: -1.0, 0.001)
        assertEquals(25.0, fr.defaultFps ?: -1.0, 0.001)
    }

    @Test
    fun vsFrameCapabilitiesStillImageOnly() {
        val r = reportOf(
            vsConfig(vsInputHeader(), formatMjpeg(1, 1), frameDiscrete(subtype = 0x07, caps = 0x01)),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertTrue(fr.stillImage)
        assertFalse(fr.fixedFrameRate)
    }

    @Test
    fun vsFrameCapabilitiesFixedFrameRateOnly() {
        val r = reportOf(
            vsConfig(vsInputHeader(), formatMjpeg(1, 1), frameDiscrete(subtype = 0x07, caps = 0x02)),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertFalse(fr.stillImage)
        assertTrue(fr.fixedFrameRate)
    }

    @Test
    fun vsFrameCapabilitiesBoth() {
        val r = reportOf(
            vsConfig(vsInputHeader(), formatMjpeg(1, 1), frameDiscrete(subtype = 0x07, caps = 0x03)),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertTrue(fr.stillImage)
        assertTrue(fr.fixedFrameRate)
    }

    @Test
    fun vsFrameCapabilitiesNone() {
        val r = reportOf(
            vsConfig(vsInputHeader(), formatMjpeg(1, 1), frameDiscrete(subtype = 0x07, caps = 0x00)),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertFalse(fr.stillImage)
        assertFalse(fr.fixedFrameRate)
    }

    @Test
    fun vsFrameBitrateAndIntervalFields() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatUncompressed(1, 1, GUID_YUY2, 16),
                frameDiscrete(
                    frameIndex = 2,
                    width = 1280,
                    height = 720,
                    minBitrate = 11_000_000L,
                    maxBitrate = 22_000_000L,
                    maxFrameBytes = 1_234_567L,
                    defaultInterval = 333333L,
                ),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertEquals(2, fr.frameIndex)
        assertEquals(1280, fr.width)
        assertEquals(720, fr.height)
        assertEquals(11_000_000L, fr.minBitrateBps)
        assertEquals(22_000_000L, fr.maxBitrateBps)
        assertEquals(1_234_567L, fr.maxFrameBytes)
        assertEquals(333333L, fr.defaultInterval100ns)
    }

    @Test
    fun vsMultipleAltSettingsSeparateStreaming() {
        val cfg = buildConfig(
            iface(1, 0, 0, 0x0E, 0x02),
            vsInputHeader(formatCount = 1, epAddr = 0x81),
            formatMjpeg(1, 1),
            iface(1, 1, 1, 0x0E, 0x02),
            vsInputHeader(formatCount = 1, epAddr = 0x81),
            formatUncompressed(1, 1, GUID_YUY2, 16),
            endpoint(0x81, 1),
        )
        val r = reportOf(cfg)
        assertEquals(2, r.streaming.size)
        assertEquals(0, r.streaming[0].altSetting)
        assertEquals(1, r.streaming[1].altSetting)
        assertEquals("MJPEG", r.streaming[0].formats[0].formatName)
        assertEquals("YUY2", r.streaming[1].formats[0].formatName)
    }

    @Test
    fun vsFrameIntervalsTruncatedWarning() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatMjpeg(1, 1),
                frameDiscrete(subtype = 0x07, intervals = listOf(333333L), declaredCount = 3),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertTrue(r.warnings.contains("VS frame intervals truncated"))
        assertEquals(listOf(30.0), fr.fpsList)
        assertEquals(30.0, fr.minFps ?: -1.0, 0.001)
    }

    @Test
    fun vsIgnoredOutputHeaderSubtypeWarns() {
        val r = reportOf(vsConfig(vsInputHeader(), csBytes(0x02, bytes(1, 2, 3))))
        assertTrue(r.warnings.contains("ignored VS subtype 0x02"))
    }

    @Test
    fun vsIgnoredStillImageFrameSubtypeWarns() {
        val r = reportOf(vsConfig(vsInputHeader(), csBytes(0x03, bytes(1, 2, 3))))
        assertTrue(r.warnings.contains("ignored VS subtype 0x03"))
    }

    @Test
    fun vsIgnoredH264SimulcastSubtypeWarns() {
        val r = reportOf(vsConfig(vsInputHeader(), csBytes(0x15, bytes(1, 2, 3))))
        assertTrue(r.warnings.contains("ignored VS subtype 0x15"))
    }

    @Test
    fun vsSimulcastFormatSubtypeClearsCurrentFormatAndLaterDescriptorsDoNotAttach() {
        for (sub in listOf(0x15, 0x18)) {
            val r = reportOf(
                vsConfig(
                    vsInputHeader(),
                    formatMjpeg(1, 1),
                    csBytes(sub, bytes(1, 2, 3)),
                    frameDiscrete(subtype = 0x07),
                    colorMatching(primaries = 1, transfer = 2, matrix = 3),
                ),
            )
            val f = r.streaming[0].formats[0]
            assertTrue(f.frames.isEmpty())
            assertNull(f.colorPrimaries)
            assertNull(f.transferCharacteristics)
            assertNull(f.matrixCoefficients)
            assertTrue(r.warnings.contains("ignored VS subtype 0x${if (sub == 0x15) "15" else "18"}"))
            assertTrue(r.warnings.contains("VS frame subtype 0x07 without matching format"))
        }
    }

    @Test
    fun vsUnknownSubtypeWarns() {
        val r = reportOf(vsConfig(vsInputHeader(), csBytes(0x77, bytes(1))))
        assertTrue(r.warnings.contains("ignored VS subtype 0x77"))
    }

    @Test
    fun vsFrameDescriptorTooShortWarns() {
        val r = reportOf(vsConfig(vsInputHeader(), formatMjpeg(1, 1), csBytes(0x07, bytes(1, 0, 2))))
        assertTrue(r.warnings.contains("VS frame descriptor too short"))
    }

    @Test
    fun vsEndpointTransferTypeResolved() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(epAddr = 0x81),
                formatMjpeg(1, 1),
                ep = endpoint(0x81, 1),
            ),
        )
        assertEquals("isochronous", r.streaming[0].endpointTransferType)
    }

    /* ------------------------------ 5. GUID ------------------------------ */

    @Test
    fun guidToStringMjpeg() {
        assertEquals(
            "47504A4D-0000-0010-8000-00AA00389B71",
            UvcDescriptor.guidToString(GUID_MJPEG, 0),
        )
    }

    @Test
    fun guidToStringYuy2() {
        assertEquals(
            "32595559-0000-0010-8000-00AA00389B71",
            UvcDescriptor.guidToString(GUID_YUY2, 0),
        )
    }

    @Test
    fun guidToStringH264() {
        assertEquals(
            "34363248-0000-0010-8000-00AA00389B71",
            UvcDescriptor.guidToString(GUID_H264, 0),
        )
    }

    @Test
    fun guidToStringWithOffset() {
        val padded = concat(bytes(1, 2, 3), GUID_MJPEG)
        assertEquals(
            "47504A4D-0000-0010-8000-00AA00389B71",
            UvcDescriptor.guidToString(padded, 3),
        )
    }

    @Test
    fun guidToStringOutOfBoundsReturnsNull() {
        assertNull(UvcDescriptor.guidToString(ByteArray(15), 0))
        assertNull(UvcDescriptor.guidToString(ByteArray(16), 1))
        assertNull(UvcDescriptor.guidToString(ByteArray(0), 0))
        assertNull(UvcDescriptor.guidToString(byteArrayOf(), Int.MAX_VALUE))
    }

    @Test
    fun guidToStringZeroOffsetAllZerosOk() {
        assertEquals(
            "00000000-0000-0000-0000-000000000000",
            UvcDescriptor.guidToString(ByteArray(16), 0),
        )
    }

    @Test
    fun guidToStringNegativeOffsetReturnsNull() {
        assertNull(UvcDescriptor.guidToString(GUID_MJPEG, -1))
    }

    @Test
    fun formatNameForGuidKnownSix() {
        assertEquals("YUY2", UvcDescriptor.formatNameForGuid("32595559-0000-0010-8000-00AA00389B71"))
        assertEquals("YUYV", UvcDescriptor.formatNameForGuid("56595559-0000-0010-8000-00AA00389B71"))
        assertEquals("UYVY", UvcDescriptor.formatNameForGuid("59565955-0000-0010-8000-00AA00389B71"))
        assertEquals("NV12", UvcDescriptor.formatNameForGuid("3231564E-0000-0010-8000-00AA00389B71"))
        assertEquals("H264", UvcDescriptor.formatNameForGuid("34363248-0000-0010-8000-00AA00389B71"))
        assertEquals("MJPG", UvcDescriptor.formatNameForGuid("47504A4D-0000-0010-8000-00AA00389B71"))
    }

    @Test
    fun formatNameForGuidUnknown() {
        assertEquals("unknown", UvcDescriptor.formatNameForGuid("00000000-0000-0000-0000-000000000000"))
        assertEquals("unknown", UvcDescriptor.formatNameForGuid(""))
    }

    @Test
    fun formatNameForGuidCaseInsensitive() {
        assertEquals("YUY2", UvcDescriptor.formatNameForGuid("32595559-0000-0010-8000-00aa00389b71"))
    }

    /* --------------------------- 6. feasibility -------------------------- */

    @Test
    fun feasibilityNoUvcInterface() {
        val r = reportOf(buildConfig(iface(0, 0, 0, 0x03, 0x00)))
        assertEquals("no_uvc_interface", r.feasibility)
    }

    @Test
    fun feasibilityBulkCapturePossible() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x82, 2),
        )
        assertEquals("bulk_capture_possible", reportOf(cfg).feasibility)
    }

    @Test
    fun feasibilityIsochronousOnly() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x81, 1),
        )
        assertEquals("isochronous_only", reportOf(cfg).feasibility)
    }

    @Test
    fun feasibilityNoStreamingEndpoint() {
        val r = reportOf(vcConfig(vcHeader()))
        assertEquals("no_streaming_endpoint", r.feasibility)
    }

    @Test
    fun feasibilityVsWithoutEndpoints() {
        val r = reportOf(vsConfig(vsInputHeader()))
        assertEquals("no_streaming_endpoint", r.feasibility)
    }

    @Test
    fun feasibilityBulkPreferredOverIso() {
        val cfg = buildConfig(
            iface(1, 0, 2, 0x0E, 0x02),
            endpoint(0x81, 1),
            endpoint(0x82, 2),
        )
        assertEquals("bulk_capture_possible", reportOf(cfg).feasibility)
    }

    @Test
    fun feasibilityNonUvcBulkIgnored() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0xFF, 0x00),
            endpoint(0x82, 2),
        )
        assertEquals("no_uvc_interface", reportOf(cfg).feasibility)
    }

    @Test
    fun feasibilityOutEndpointDoesNotCount() {
        val cfg = buildConfig(
            iface(1, 0, 1, 0x0E, 0x02),
            endpoint(0x02, 2),
        )
        assertEquals("no_streaming_endpoint", reportOf(cfg).feasibility)
    }

    @Test
    fun feasibilityNotesExactAndDistinct() {
        val bulk = UvcDescriptor.feasibilityNote("bulk_capture_possible")
        val iso = UvcDescriptor.feasibilityNote("isochronous_only")
        val none = UvcDescriptor.feasibilityNote("no_streaming_endpoint")
        val noUvc = UvcDescriptor.feasibilityNote("no_uvc_interface")
        assertEquals("设备提供 bulk IN 流端点，理论上可用 bulkTransfer 取流（本工具只探测不取流）", bulk)
        assertEquals(
            "视频流端点只有等时（isochronous）传输；Android UsbDeviceConnection 没有等时传输 API，本机无法取流，仅报告描述符能力",
            iso,
        )
        assertEquals(
            "发现了 UVC 接口但没有可用的视频流 IN 端点（可能尚未设置 alternate setting 或非标准实现）",
            none,
        )
        assertEquals("当前配置里没有 USB 视频类（class 0x0E）接口", noUvc)
        assertEquals(4, setOf(bulk, iso, none, noUvc).size)
    }

    @Test
    fun reportFeasibilityNoteMatchesFeasibility() {
        val cfg = buildConfig(iface(1, 0, 1, 0x0E, 0x02), endpoint(0x81, 1))
        val r = reportOf(cfg)
        assertEquals(UvcDescriptor.feasibilityNote(r.feasibility), r.feasibilityNote)
    }

    /* ----------------------------- 7. errors ----------------------------- */

    @Test
    fun parseEmpty() {
        val r = UvcDescriptor.parse(ByteArray(0))
        assertFalse(r.ok)
        assertEquals("empty", r.error)
        assertNull(r.report)
    }

    @Test
    fun parseZeroLength() {
        val r = UvcDescriptor.parse(bytes(0, 0, 0))
        assertFalse(r.ok)
        assertEquals("zero_length", r.error)
    }

    @Test
    fun parseBadLengthOne() {
        val r = UvcDescriptor.parse(bytes(1, 0x02, 0))
        assertFalse(r.ok)
        assertEquals("bad_length", r.error)
    }

    @Test
    fun parseTruncatedTopLevelDescriptor() {
        val cfg = concat(configHeader(12), bytes(5, 0x04, 1))
        val r = UvcDescriptor.parse(cfg)
        assertFalse(r.ok)
        assertEquals("truncated", r.error)
    }

    @Test
    fun parseTruncatedByWTotalLength() {
        val full = concat(configHeader(11), iface(0))
        val r = UvcDescriptor.parse(full)
        assertFalse(r.ok)
        assertEquals("truncated", r.error)
    }

    @Test
    fun parseBadConfigType() {
        val r = UvcDescriptor.parse(bytes(9, 0x04, 9, 0, 1, 1, 0, 0x80, 250))
        assertFalse(r.ok)
        assertEquals("bad_config", r.error)
    }

    @Test
    fun parseBadConfigLengthEight() {
        val r = UvcDescriptor.parse(bytes(8, 0x02, 9, 0, 1, 1, 0, 0x80, 250))
        assertFalse(r.ok)
        assertEquals("bad_config", r.error)
    }

    @Test
    fun parseTooLarge() {
        val r = UvcDescriptor.parse(configHeader(16385))
        assertFalse(r.ok)
        assertEquals("too_large", r.error)
    }

    @Test
    fun parseMaxAllowedTotalLength() {
        val filler = ByteArray(8186 * 2) { if (it % 2 == 0) 2.toByte() else 0x03.toByte() }
        val cfg = concat(configHeader(16384), bytes(3, 0x03, 0), filler)
        assertEquals(16384, cfg.size)
        val r = UvcDescriptor.parse(cfg)
        assertTrue(r.ok)
    }

    @Test
    fun parseNoUvcStillOk() {
        val r = UvcDescriptor.parse(buildConfig(iface(0, 0, 0, 0x03, 0x00)))
        assertTrue(r.ok)
        assertNull(r.error)
        assertEquals("no_uvc_interface", r.report!!.feasibility)
    }

    @Test
    fun parseTrailingBytesAfterWTotalLengthIgnored() {
        val base = buildConfig(iface(0, 0, 0, 0x0E, 0x01))
        val r = reportOf(concat(base, bytes(0xAA, 0xBB, 0xCC)))
        assertEquals(1, r.interfaces.size)
    }

    @Test
    fun parseShorterThanWTotalLengthReturnsTruncated() {
        val cfg = concat(configHeader(100), iface(0, 0, 0, 0x0E, 0x01))
        val r = UvcDescriptor.parse(cfg)
        assertFalse(r.ok)
        assertEquals("truncated", r.error)
    }

    /* --------------------------- 8. robustness --------------------------- */

    @Test
    fun parseUnknownTopLevelDescriptorsSkipped() {
        val cfg = buildConfig(
            iface(0, 0, 0, 0x0E, 0x01),
            bytes(4, 0x03, 1, 2),
            bytes(3, 0x0B, 0),
            bytes(5, 0x21, 0, 0, 0),
        )
        val r = reportOf(cfg)
        assertEquals(1, r.interfaces.size)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun parseUnknownCsSubtypeWarningsDedup() {
        val cfg = vcConfig(csBytes(0x77, bytes(1)), csBytes(0x77, bytes(2)))
        val r = reportOf(cfg)
        assertEquals(listOf("unknown CS subtype 0x77"), r.warnings)
    }

    @Test
    fun parseShortClassDescriptorWarnsAndSkips() {
        val cfg = vcConfig(
            csBytes(0x01, bytes(1)),
            cameraTerminal(),
            selectorUnit(3, listOf(1)),
        )
        val r = reportOf(cfg)
        assertTrue(r.warnings.contains("VC header too short"))
        assertEquals(1, r.control!!.terminals.size)
        assertEquals(1, r.control!!.units.size)
    }

    @Test
    fun parseCsWithoutInterfaceDoesNotCrash() {
        val cfg = buildConfig(vcHeader(), cameraTerminal())
        val r = reportOf(cfg)
        assertTrue(r.interfaces.isEmpty())
        assertNull(r.control)
        assertTrue(r.streaming.isEmpty())
        assertEquals("no_uvc_interface", r.feasibility)
    }

    @Test
    fun parseNonUvcCsDescriptorIgnored() {
        val cfg = buildConfig(
            iface(0, 0, 0, 0x03, 0x00),
            vcHeader(),
        )
        val r = reportOf(cfg)
        assertNull(r.control)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun parseInterfaceTooShortWarns() {
        val cfg = buildConfig(bytes(4, 0x04, 1, 0))
        val r = reportOf(cfg)
        assertTrue(r.warnings.contains("interface descriptor too short"))
        assertTrue(r.interfaces.isEmpty())
    }

    @Test
    fun parseEndpointWithoutInterfaceIgnored() {
        val cfg = buildConfig(endpoint(0x81, 1))
        val r = reportOf(cfg)
        assertTrue(r.interfaces.isEmpty())
    }

    @Test
    fun parseVsWithoutHeaderStillGroupsFormats() {
        val r = reportOf(vsConfig(formatMjpeg(1, 1)))
        assertEquals(1, r.streaming.size)
        assertEquals(1, r.streaming[0].formats.size)
        assertEquals("MJPEG", r.streaming[0].formats[0].formatName)
    }

    @Test
    fun parseContinuousFrameShortWarns() {
        val shortContinuous = csBytes(
            0x07,
            concat(
                bytes(1, 0),
                le16(640),
                le16(480),
                le32(10_000_000L),
                le32(20_000_000L),
                le32(614400L),
                le32(333333L),
                bytes(0),
            ),
        )
        val r = reportOf(vsConfig(vsInputHeader(), formatMjpeg(1, 1), shortContinuous))
        assertTrue(r.warnings.contains("VS frame continuous interval descriptor too short"))
        val fr = r.streaming[0].formats[0].frames[0]
        assertTrue(fr.continuous)
        assertNull(fr.minFps)
    }

    /* ------------------------- 9. control names -------------------------- */

    @Test
    fun cameraControlNamesZero() {
        assertTrue(UvcDescriptor.cameraControlNames(0L).isEmpty())
    }

    @Test
    fun cameraControlNamesBits0And3And14() {
        val bits = (1L shl 0) or (1L shl 3) or (1L shl 14)
        assertEquals(
            listOf("Scanning Mode", "Exposure Time (Absolute)", "Roll (Relative)"),
            UvcDescriptor.cameraControlNames(bits),
        )
    }

    @Test
    fun cameraControlNamesBits16ReservedAnd17FocusAuto() {
        assertEquals(
            listOf("Focus, Auto"),
            UvcDescriptor.cameraControlNames((1L shl 16) or (1L shl 17)),
        )
    }

    @Test
    fun cameraControlNamesHugeBitsSafe() {
        val names = UvcDescriptor.cameraControlNames(-1L)
        assertEquals(20, names.size)
        assertEquals("Region of Interest", names.last())
    }

    @Test
    fun processingControlNamesZero() {
        assertTrue(UvcDescriptor.processingControlNames(0L).isEmpty())
    }

    @Test
    fun processingControlNamesBits0And6And17() {
        val bits = (1L shl 0) or (1L shl 6) or (1L shl 17)
        assertEquals(
            listOf("Brightness", "White Balance Temperature", "Analog Video Lock Status"),
            UvcDescriptor.processingControlNames(bits),
        )
    }

    @Test
    fun processingControlNamesBit16() {
        assertEquals(
            listOf("Analog Video Standard"),
            UvcDescriptor.processingControlNames(1L shl 16),
        )
    }

    /* ---------------------------- 10. parseArgs -------------------------- */

    @Test
    fun parseArgsDefaultsToProbe() {
        val r = UvcDescriptor.parseArgs(obj())
        assertNull(r.error)
        assertEquals("probe", r.action)
        assertNull(r.deviceId)
        assertNull(r.vidPid)
    }

    @Test
    fun parseArgsNullActionDefaultsToProbe() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonNull))
        assertNull(r.error)
        assertEquals("probe", r.action)
    }

    @Test
    fun parseArgsList() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonPrimitive("list")))
        assertNull(r.error)
        assertEquals("list", r.action)
    }

    @Test
    fun parseArgsProbeExplicit() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonPrimitive("probe")))
        assertNull(r.error)
        assertEquals("probe", r.action)
    }

    @Test
    fun parseArgsActionUnknownString() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonPrimitive("status")))
        assertEquals("action 仅支持 list 或 probe", r.error)
        assertEquals("probe", r.action)
    }

    @Test
    fun parseArgsActionNumber() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonPrimitive(1)))
        assertEquals("action 必须为字符串 list 或 probe", r.error)
    }

    @Test
    fun parseArgsActionBoolean() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonPrimitive(true)))
        assertEquals("action 必须为字符串 list 或 probe", r.error)
    }

    @Test
    fun parseArgsActionArray() {
        val r = UvcDescriptor.parseArgs(obj("action" to JsonArray(listOf(JsonPrimitive("list")))))
        assertEquals("action 必须为字符串 list 或 probe", r.error)
    }

    @Test
    fun parseArgsActionObject() {
        val r = UvcDescriptor.parseArgs(obj("action" to buildJsonObject { }))
        assertEquals("action 必须为字符串 list 或 probe", r.error)
    }

    @Test
    fun parseArgsDeviceIdStringInvalid() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonPrimitive("5")))
        assertEquals("device_id 必须为整数", r.error)
    }

    @Test
    fun parseArgsDeviceIdDecimalInvalid() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonPrimitive(1.5)))
        assertEquals("device_id 必须为整数", r.error)
    }

    @Test
    fun parseArgsDeviceIdBooleanInvalid() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonPrimitive(true)))
        assertEquals("device_id 必须为整数", r.error)
    }

    @Test
    fun parseArgsDeviceIdZeroInvalid() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonPrimitive(0)))
        assertEquals("device_id 必须为正整数", r.error)
    }

    @Test
    fun parseArgsDeviceIdNegativeInvalid() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonPrimitive(-1)))
        assertEquals("device_id 必须为正整数", r.error)
    }

    @Test
    fun parseArgsDeviceIdValid() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonPrimitive(7)))
        assertNull(r.error)
        assertEquals(7, r.deviceId)
        assertNull(r.vidPid)
    }

    @Test
    fun parseArgsDeviceIdNull() {
        val r = UvcDescriptor.parseArgs(obj("device_id" to JsonNull))
        assertNull(r.error)
        assertNull(r.deviceId)
    }

    @Test
    fun parseArgsVidPidNonString() {
        val r = UvcDescriptor.parseArgs(obj("vid_pid" to JsonPrimitive(123)))
        assertEquals("vid_pid 必须为字符串", r.error)
    }

    @Test
    fun parseArgsVidPidInvalidFormats() {
        val invalid = listOf(
            "046d0825", "046:0825", "046d:08250", "zzzz:0825", "046d:0825:00", "046d-0825", "",
        )
        for (v in invalid) {
            val r = UvcDescriptor.parseArgs(obj("vid_pid" to JsonPrimitive(v)))
            assertEquals("vid_pid 格式应为 xxxx:yyyy（4 位十六进制冒号分隔，如 046d:0825）", r.error)
        }
    }

    @Test
    fun parseArgsVidPidValidLowercase() {
        val r = UvcDescriptor.parseArgs(obj("vid_pid" to JsonPrimitive("046d:0825")))
        assertNull(r.error)
        assertEquals("046d:0825", r.vidPid)
    }

    @Test
    fun parseArgsVidPidUppercaseNormalized() {
        val r = UvcDescriptor.parseArgs(obj("vid_pid" to JsonPrimitive("046D:0825")))
        assertNull(r.error)
        assertEquals("046d:0825", r.vidPid)
    }

    @Test
    fun parseArgsVidPidTrimmed() {
        val r = UvcDescriptor.parseArgs(obj("vid_pid" to JsonPrimitive(" 046d:0825 ")))
        assertNull(r.error)
        assertEquals("046d:0825", r.vidPid)
    }

    @Test
    fun parseArgsVidPidNull() {
        val r = UvcDescriptor.parseArgs(obj("vid_pid" to JsonNull))
        assertNull(r.error)
        assertNull(r.vidPid)
    }

    @Test
    fun parseArgsMutualExclusion() {
        val r = UvcDescriptor.parseArgs(
            obj(
                "device_id" to JsonPrimitive(1),
                "vid_pid" to JsonPrimitive("046d:0825"),
            ),
        )
        assertEquals("device_id 与 vid_pid 只能二选一", r.error)
        assertEquals("probe", r.action)
        assertNull(r.deviceId)
        assertNull(r.vidPid)
    }

    @Test
    fun parseArgsActionErrorPriorityOverMutualExclusion() {
        val r = UvcDescriptor.parseArgs(
            obj(
                "action" to JsonPrimitive("bad"),
                "device_id" to JsonPrimitive(1),
                "vid_pid" to JsonPrimitive("046d:0825"),
            ),
        )
        assertEquals("action 仅支持 list 或 probe", r.error)
    }

    @Test
    fun parseArgsDeviceIdErrorPriorityOverVidPidError() {
        val r = UvcDescriptor.parseArgs(
            obj(
                "device_id" to JsonPrimitive(0),
                "vid_pid" to JsonPrimitive("bad"),
            ),
        )
        assertEquals("device_id 必须为正整数", r.error)
    }

    @Test
    fun parseArgsErrorResetsFields() {
        val r = UvcDescriptor.parseArgs(
            obj(
                "action" to JsonPrimitive("list"),
                "device_id" to JsonPrimitive(1),
                "vid_pid" to JsonPrimitive("046d:0825"),
            ),
        )
        assertEquals("probe", r.action)
        assertNull(r.deviceId)
        assertNull(r.vidPid)
        assertNotNull(r.error)
    }

    /* -------------------------- 11. selectCandidate ---------------------- */

    @Test
    fun selectCandidateByDeviceId() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825), UvcCandidate(2, 0x1234, 0x5678))
        val s = UvcDescriptor.selectCandidate(c, deviceId = 2, vidPid = null)
        assertNull(s.error)
        assertEquals(2, s.deviceId)
    }

    @Test
    fun selectCandidateByDeviceIdNotFound() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825))
        val s = UvcDescriptor.selectCandidate(c, deviceId = 9, vidPid = null)
        assertEquals("未找到 deviceId=9 的 UVC 设备", s.error)
        assertNull(s.deviceId)
    }

    @Test
    fun selectCandidateByVidPidUnique() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825), UvcCandidate(2, 0x1234, 0x5678))
        val s = UvcDescriptor.selectCandidate(c, deviceId = null, vidPid = "046d:0825")
        assertNull(s.error)
        assertEquals(1, s.deviceId)
    }

    @Test
    fun selectCandidateByVidPidUppercaseInput() {
        val c = listOf(UvcCandidate(3, 0x046d, 0x0825))
        val s = UvcDescriptor.selectCandidate(c, deviceId = null, vidPid = "046D:0825")
        assertNull(s.error)
        assertEquals(3, s.deviceId)
    }

    @Test
    fun selectCandidateByVidPidNone() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825))
        val s = UvcDescriptor.selectCandidate(c, deviceId = null, vidPid = "0000:0000")
        assertEquals("未找到 VID:PID=0000:0000 的 UVC 设备", s.error)
    }

    @Test
    fun selectCandidateByVidPidMultiple() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825), UvcCandidate(2, 0x046d, 0x0825))
        val s = UvcDescriptor.selectCandidate(c, deviceId = null, vidPid = "046d:0825")
        assertEquals("有多台 VID:PID=046d:0825 的 UVC 设备，请用 device_id 指定", s.error)
    }

    @Test
    fun selectCandidateDefaultNone() {
        val s = UvcDescriptor.selectCandidate(emptyList(), deviceId = null, vidPid = null)
        assertEquals("未发现 USB 视频类（UVC）设备", s.error)
    }

    @Test
    fun selectCandidateDefaultSingle() {
        val c = listOf(UvcCandidate(5, 0x046d, 0x0825))
        val s = UvcDescriptor.selectCandidate(c, deviceId = null, vidPid = null)
        assertNull(s.error)
        assertEquals(5, s.deviceId)
    }

    @Test
    fun selectCandidateDefaultMultiple() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825), UvcCandidate(2, 0x1234, 0x5678))
        val s = UvcDescriptor.selectCandidate(c, deviceId = null, vidPid = null)
        assertEquals("发现多台 UVC 设备，请用 device_id 或 vid_pid 指定", s.error)
    }

    @Test
    fun selectCandidateDeviceIdIgnoresVidPidMatch() {
        val c = listOf(UvcCandidate(1, 0x046d, 0x0825), UvcCandidate(2, 0x046d, 0x0825))
        val s = UvcDescriptor.selectCandidate(c, deviceId = 1, vidPid = null)
        assertEquals(1, s.deviceId)
        assertNull(s.error)
    }

    /* ------------------------------ 12. LIMITS --------------------------- */

    @Test
    fun limitsSizeSeven() {
        assertEquals(7, UvcDescriptor.LIMITS.size)
    }

    @Test
    fun limitsKeywordsPresent() {
        val all = UvcDescriptor.LIMITS.joinToString("\n")
        assertTrue(all.contains("claim"))
        assertTrue(all.contains("等时"))
        assertTrue(all.contains("UVC 1.1/1.5"))
        assertTrue(all.contains("otg_request"))
        assertTrue(all.contains("配置索引 0"))
    }

    @Test
    fun limitsEachNonEmpty() {
        for (l in UvcDescriptor.LIMITS) {
            assertTrue(l.isNotBlank())
        }
    }

    @Test
    fun limitsSpecificEntries() {
        assertTrue(UvcDescriptor.LIMITS[0].contains("不 claim 接口"))
        assertTrue(UvcDescriptor.LIMITS[1].contains("没有等时"))
        assertTrue(UvcDescriptor.LIMITS[2].contains("UVC 1.1/1.5"))
        assertTrue(UvcDescriptor.LIMITS[5].contains("otg_request"))
        assertTrue(UvcDescriptor.LIMITS[6].contains("配置索引 0"))
    }

    /* ------------------- 13. R167 spec compliance additions ------------------- */

    @Test
    fun cameraTerminalBit7IrisAbsoluteAndBit8IrisRelative() {
        val abs = reportOf(vcConfig(cameraTerminal(controls = listOf(0x80, 0x00, 0x00))))
            .control!!.terminals[0]
        assertEquals(listOf("Iris (Absolute)"), abs.controlBits)
        val rel = reportOf(vcConfig(cameraTerminal(controls = listOf(0x00, 0x01, 0x00))))
            .control!!.terminals[0]
        assertEquals(listOf("Iris (Relative)"), rel.controlBits)
    }

    @Test
    fun cameraTerminalBits15And16ReservedNotOutput() {
        val t = reportOf(vcConfig(cameraTerminal(controls = listOf(0x00, 0x80, 0x01))))
            .control!!.terminals[0]
        assertTrue(t.controlBits.isEmpty())
    }

    @Test
    fun cameraTerminalBits17To21Names() {
        // byte2 = 0x3E -> bits 17,18,19,20,21
        val t = reportOf(vcConfig(cameraTerminal(controls = listOf(0x00, 0x00, 0x3E))))
            .control!!.terminals[0]
        assertEquals(
            listOf("Focus, Auto", "Privacy", "Focus, Simple", "Window", "Region of Interest"),
            t.controlBits,
        )
    }

    @Test
    fun cameraTerminalBits22And23ReservedNotOutput() {
        val t = reportOf(vcConfig(cameraTerminal(controls = listOf(0x00, 0x00, 0xC0))))
            .control!!.terminals[0]
        assertTrue(t.controlBits.isEmpty())
    }

    @Test
    fun cameraTerminalControlsTruncatedLen16Warns() {
        val r = reportOf(vcConfig(cameraTerminal(controlSize = 3, controls = listOf(0x01))))
        assertTrue(r.warnings.contains("VC camera terminal controls truncated"))
        assertEquals(listOf("Scanning Mode"), r.control!!.terminals[0].controlBits)
    }

    @Test
    fun cameraTerminalLen14WarnsAndSkips() {
        val shortCamera = csBytes(
            0x02,
            concat(bytes(1), le16(0x0201), bytes(0, 0), le16(0), le16(0), le16(0)),
        )
        assertEquals(14, shortCamera[0].toInt() and 0xFF)
        val r = reportOf(vcConfig(shortCamera))
        assertTrue(r.warnings.contains("VC camera terminal too short"))
        assertNull(r.control)
    }

    @Test
    fun vcHeaderLen11WarnsTooShort() {
        val header = csBytes(0x01, concat(le16(0x0110), le16(100), le32(48_000_000L)))
        assertEquals(11, header[0].toInt() and 0xFF)
        val r = reportOf(vcConfig(header))
        assertTrue(r.warnings.contains("VC header too short"))
        assertNull(r.control)
    }

    @Test
    fun vcHeaderInterfacesTruncatedWarnsAndTruncates() {
        val header = csBytes(
            0x01,
            concat(le16(0x0110), le16(100), le32(48_000_000L), bytes(3), bytes(1)),
        )
        val r = reportOf(vcConfig(header))
        assertTrue(r.warnings.contains("VC header interfaces truncated"))
        assertEquals(listOf(1), r.control!!.header!!.interfacesInCollection)
    }

    @Test
    fun selectorUnitTooShortP2Len7Warns() {
        val selector = csBytes(0x04, concat(bytes(3, 2), bytes(1), bytes(0)))
        assertEquals(7, selector[0].toInt() and 0xFF)
        val r = reportOf(vcConfig(selector))
        assertTrue(r.warnings.contains("VC selector unit too short"))
        assertNull(r.control)
    }

    @Test
    fun processingUnitTooShortControlSize3Len12Warns() {
        val processing = csBytes(
            0x05,
            concat(bytes(4, 1), le16(32), bytes(3), bytes(0, 0, 0), bytes(0)),
        )
        assertEquals(12, processing[0].toInt() and 0xFF)
        val r = reportOf(vcConfig(processing))
        assertTrue(r.warnings.contains("VC processing unit too short"))
        assertNull(r.control)
    }

    @Test
    fun extensionUnitTooShortP1Cs1Len25Warns() {
        val extension = csBytes(
            0x06,
            concat(bytes(5), GUID_MJPEG, bytes(1, 1), bytes(1), bytes(1), bytes(0)),
        )
        assertEquals(25, extension[0].toInt() and 0xFF)
        val r = reportOf(vcConfig(extension))
        assertTrue(r.warnings.contains("VC extension unit too short"))
        assertNull(r.control)
    }

    @Test
    fun processingControlBit18ContrastAuto() {
        val u = reportOf(vcConfig(processingUnit(4, 1, controlSize = 3, controls = listOf(0, 0, 0x04))))
            .control!!.units[0]
        assertEquals(listOf("Contrast, Auto"), u.controlBits)
    }

    @Test
    fun processingControlBits19To23ReservedNotOutput() {
        val u = reportOf(vcConfig(processingUnit(4, 1, controlSize = 3, controls = listOf(0, 0, 0xF8))))
            .control!!.units[0]
        assertTrue(u.controlBits.isEmpty())
    }

    @Test
    fun processingControlSize4WarnsAndReadsFirst3Bytes() {
        val r = reportOf(
            vcConfig(processingUnit(4, 1, controlSize = 4, controls = listOf(0x01, 0, 0, 0x01))),
        )
        assertTrue(r.warnings.contains("VC processing unit bmControls larger than 3 bytes; extra bytes ignored"))
        assertEquals(listOf("Brightness"), r.control!!.units[0].controlBits)
    }

    @Test
    fun vsFormatUncompressedLen26WarnsAndNoFormat() {
        val short = formatUncompressed(1, 1, GUID_YUY2, 16).copyOf(26).also { it[0] = 26.toByte() }
        val r = reportOf(vsConfig(vsInputHeader(), short))
        assertTrue(r.warnings.contains("VS format uncompressed too short"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }

    @Test
    fun vsFormatMjpegLen10WarnsAndNoFormat() {
        val short = formatMjpeg(1, 1).copyOf(10).also { it[0] = 10.toByte() }
        val r = reportOf(vsConfig(vsInputHeader(), short))
        assertTrue(r.warnings.contains("VS format mjpeg too short"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }

    @Test
    fun vsFormatFrameBasedLen27WarnsAndNoFormat() {
        val short = formatFrameBased(1, 1, GUID_YUY2, 16).copyOf(27).also { it[0] = 27.toByte() }
        val r = reportOf(vsConfig(vsInputHeader(), short))
        assertTrue(r.warnings.contains("VS format frame_based too short"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }

    @Test
    fun vsFormatStreamBasedLen23WarnsAndNoFormat() {
        val short = formatStreamBased(1, GUID_YUY2, 188L).copyOf(23).also { it[0] = 23.toByte() }
        val r = reportOf(vsConfig(vsInputHeader(), short))
        assertTrue(r.warnings.contains("VS format stream_based too short"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }

    @Test
    fun vsFormatDvLen8WarnsAndNoFormat() {
        val short = formatDv(1).copyOf(8).also { it[0] = 8.toByte() }
        val r = reportOf(vsConfig(vsInputHeader(), short))
        assertTrue(r.warnings.contains("VS format dv too short"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }

    @Test
    fun configTotalLengthZeroReturnsBadConfig() {
        val r = UvcDescriptor.parse(configHeader(0))
        assertFalse(r.ok)
        assertEquals("bad_config", r.error)
    }

    @Test
    fun configTotalLengthGreaterThanBytesReturnsTruncated() {
        val r = UvcDescriptor.parse(configHeader(100))
        assertFalse(r.ok)
        assertEquals("truncated", r.error)
    }

    @Test
    fun frameBasedFrameDiscreteFieldsAndFps() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatFrameBased(1, 1, GUID_H264, 0, variableSize = 1),
                frameBasedFrameDiscrete(
                    frameIndex = 2,
                    width = 1280,
                    height = 720,
                    minBitrate = 11_000_000L,
                    maxBitrate = 22_000_000L,
                    defaultInterval = 333333L,
                    bytesPerLine = 2560L,
                    intervals = listOf(333333L, 400000L),
                ),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertEquals(2, fr.frameIndex)
        assertEquals(1280, fr.width)
        assertEquals(720, fr.height)
        assertEquals(11_000_000L, fr.minBitrateBps)
        assertEquals(22_000_000L, fr.maxBitrateBps)
        assertEquals(0L, fr.maxFrameBytes)
        assertEquals(333333L, fr.defaultInterval100ns)
        assertFalse(fr.continuous)
        assertEquals(listOf(30.0, 25.0), fr.fpsList)
        assertEquals(25.0, fr.minFps ?: -1.0, 0.001)
        assertEquals(30.0, fr.maxFps ?: -1.0, 0.001)
        assertEquals(30.0, fr.defaultFps ?: -1.0, 0.001)
    }

    @Test
    fun frameBasedFrameContinuousFieldsAndFps() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatFrameBased(1, 1, GUID_H264, 0, variableSize = 1),
                frameBasedFrameContinuous(
                    width = 640,
                    height = 480,
                    minBitrate = 10_000_000L,
                    maxBitrate = 20_000_000L,
                    defaultInterval = 400000L,
                    bytesPerLine = 1280L,
                    minInterval = 333333L,
                    maxInterval = 1_000_000L,
                ),
            ),
        )
        val fr = r.streaming[0].formats[0].frames[0]
        assertTrue(fr.continuous)
        assertTrue(fr.fpsList.isEmpty())
        assertEquals(640, fr.width)
        assertEquals(480, fr.height)
        assertEquals(0L, fr.maxFrameBytes)
        assertEquals(400000L, fr.defaultInterval100ns)
        assertEquals(30.0, fr.maxFps ?: -1.0, 0.001)
        assertEquals(10.0, fr.minFps ?: -1.0, 0.001)
        assertEquals(25.0, fr.defaultFps ?: -1.0, 0.001)
    }

    @Test
    fun frameBasedFrameIntervalsTruncatedWarns() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatFrameBased(1, 1, GUID_H264, 0, variableSize = 1),
                frameBasedFrameDiscrete(
                    intervals = listOf(333333L),
                    declaredCount = 3,
                ),
            ),
        )
        assertTrue(r.warnings.contains("VS frame intervals truncated"))
        assertEquals(listOf(30.0), r.streaming[0].formats[0].frames[0].fpsList)
    }

    @Test
    fun vsFrameMismatchMjpegFrameAfterUncompressedWarnsAndNotAttached() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                formatUncompressed(1, 1, GUID_YUY2, 16),
                frameDiscrete(subtype = 0x07),
            ),
        )
        assertTrue(r.warnings.contains("VS frame subtype 0x07 without matching format"))
        assertTrue(r.streaming[0].formats[0].frames.isEmpty())
    }

    @Test
    fun vsFrameWithoutFormatWarns() {
        val r = reportOf(vsConfig(vsInputHeader(), frameDiscrete()))
        assertTrue(r.warnings.contains("VS frame subtype 0x05 without matching format"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }

    @Test
    fun vsReservedSubtypesIgnoredAndWarned() {
        val r = reportOf(
            vsConfig(
                vsInputHeader(),
                csBytes(0x08, bytes(1)),
                csBytes(0x09, bytes(1)),
                csBytes(0x0B, bytes(1)),
                csBytes(0x0E, bytes(1)),
                csBytes(0x0F, bytes(1)),
            ),
        )
        assertTrue(r.warnings.contains("ignored VS subtype 0x08"))
        assertTrue(r.warnings.contains("ignored VS subtype 0x09"))
        assertTrue(r.warnings.contains("ignored VS subtype 0x0B"))
        assertTrue(r.warnings.contains("ignored VS subtype 0x0E"))
        assertTrue(r.warnings.contains("ignored VS subtype 0x0F"))
        assertTrue(r.streaming[0].formats.isEmpty())
    }
}
