package com.dc.andagent.vpn

import com.dc.andagent.tools.PcapParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VpnTelemetryCaptureTest {

    /** 60 字节 IPv4+UDP 报文：头部全 0（除 version/IHL/proto），28 字节之后载荷填 0xAB。 */
    private fun dnsPacket(): ByteArray = ByteArray(60).also { buf ->
        buf[0] = 0x45
        buf[9] = 17
        for (i in 28 until buf.size) buf[i] = 0xAB.toByte()
    }

    @Before
    fun setUp() {
        VpnTelemetry.beginSession()
        VpnTelemetry.setPayloadCapture(false)
    }

    @After
    fun tearDown() {
        VpnTelemetry.setPayloadCapture(false)
        VpnTelemetry.beginSession()
    }

    private fun recordAt(bytes: ByteArray, offset: Int): IntArray {
        val buf = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
        return intArrayOf(buf.int, buf.int, buf.int, buf.int) // sec, usec, incl, orig
    }

    @Test
    fun metadataModeKeepsOnlyHeaderAndRecordsOriginalLength() {
        VpnTelemetry.capture(1_000L, dnsPacket(), outbound = true)

        val snap = VpnTelemetry.snapshot()
        assertEquals(1L, snap.getValue("capturedPackets"))
        assertEquals(1L, snap.getValue("metadataOnlyPackets"))
        assertEquals(0L, snap.getValue("payloadCapture"))

        val bytes = VpnTelemetry.exportPcapBytes()
        assertEquals(24 + 16 + 28, bytes.size)
        val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(0xA1B2C3D4.toInt(), magic)

        val rec = recordAt(bytes, 24)
        assertEquals(28, rec[2]) // caplen
        assertEquals(60, rec[3]) // origlen
        // 28 字节记录体之后直接结束，没有把载荷尾部（0xAB）写进 pcap
        for (i in 40 until bytes.size) {
            assertFalse("payload byte leaked at $i", bytes[i] == 0xAB.toByte())
        }
        assertTrue(bytes.size == 24 + 16 + 28)
    }

    @Test
    fun payloadModeKeepsFullPacket() {
        VpnTelemetry.setPayloadCapture(true)
        VpnTelemetry.capture(1_000L, dnsPacket(), outbound = true)

        val snap = VpnTelemetry.snapshot()
        assertEquals(1L, snap.getValue("capturedPackets"))
        assertEquals(0L, snap.getValue("metadataOnlyPackets"))
        assertEquals(1L, snap.getValue("payloadCapture"))

        val bytes = VpnTelemetry.exportPcapBytes()
        assertEquals(24 + 16 + 60, bytes.size)
        val rec = recordAt(bytes, 24)
        assertEquals(60, rec[2])
        assertEquals(60, rec[3])
        assertEquals(0xAB.toByte(), bytes[40 + 59])
    }

    @Test
    fun switchingModeMidSessionExportsMixedRecords() {
        VpnTelemetry.capture(1_000L, dnsPacket(), outbound = true)
        VpnTelemetry.setPayloadCapture(true)
        VpnTelemetry.capture(2_000L, dnsPacket(), outbound = false)

        val snap = VpnTelemetry.snapshot()
        assertEquals(2L, snap.getValue("capturedPackets"))
        assertEquals(1L, snap.getValue("metadataOnlyPackets"))

        val bytes = VpnTelemetry.exportPcapBytes()
        val first = recordAt(bytes, 24)
        assertEquals(28, first[2])
        assertEquals(60, first[3])
        val secondOffset = 24 + 16 + first[2]
        val second = recordAt(bytes, secondOffset)
        assertEquals(60, second[2])
        assertEquals(60, second[3])
        assertEquals(24 + 16 + 28 + 16 + 60, bytes.size)
    }

    @Test
    fun beginSessionDoesNotResetPayloadCapture() {
        VpnTelemetry.setPayloadCapture(true)
        VpnTelemetry.beginSession()
        assertTrue(VpnTelemetry.payloadCapture)
        assertEquals(1L, VpnTelemetry.snapshot().getValue("payloadCapture"))
    }

    @Test
    fun metadataPcapParsesWithoutDnsRecords() {
        VpnTelemetry.capture(1_000L, dnsPacket(), outbound = true)
        val result = PcapParser.parse(VpnTelemetry.exportPcapBytes().inputStream())
        assertEquals(1L, result.summary.packets)
        assertTrue(result.dns.isEmpty())
        assertTrue(result.summary.domains.isEmpty())
    }

    @Test
    fun exportSnapshotReportsActualPayloadEvenAfterSwitchIsTurnedOff() {
        VpnTelemetry.setPayloadCapture(true)
        VpnTelemetry.capture(1_000L, dnsPacket(), outbound = true)
        VpnTelemetry.setPayloadCapture(false)
        VpnTelemetry.capture(2_000L, dnsPacket(), outbound = false)

        // 当前开关已是 false，但缓冲里仍有上一包载荷：快照必须如实报告
        val snap = VpnTelemetry.exportPcapSnapshot()
        assertEquals(2, snap.packets)
        assertEquals(1, snap.payloadPackets)
        assertTrue(snap.hasPayload)
        assertEquals(0L, VpnTelemetry.snapshot().getValue("payloadCapture"))
        assertEquals(1L, VpnTelemetry.snapshot().getValue("payloadPackets"))
        assertEquals(24 + 16 + 60 + 16 + 28, snap.bytes.size)
    }

    @Test
    fun exportSnapshotReportsNoPayloadWhenOnlyMetadataWasCaptured() {
        VpnTelemetry.capture(1_000L, dnsPacket(), outbound = true)
        VpnTelemetry.setPayloadCapture(true) // 仅切换开关，不能再抓一包
        val snap = VpnTelemetry.exportPcapSnapshot()
        assertEquals(1, snap.packets)
        assertEquals(0, snap.payloadPackets)
        assertFalse(snap.hasPayload)
        assertEquals(0L, VpnTelemetry.snapshot().getValue("payloadPackets"))
    }

    @Test
    fun exportedBytesStayIndependentOfReusedInputBuffer() {
        val buffer = dnsPacket()
        VpnTelemetry.capture(1_000L, buffer, outbound = true)
        // 模拟调用方复用同一接收缓冲区：capture 后覆写原数组
        buffer.fill(0)

        val bytes = VpnTelemetry.exportPcapBytes()
        assertEquals(24 + 16 + 28, bytes.size)
        assertEquals(0x45.toByte(), bytes[24 + 16]) // 保留的 IP 头首字节未被覆写影响
        for (i in 40 until bytes.size) assertFalse(bytes[i] == 0xAB.toByte())
    }

    @Test
    fun captureBudgetCapsAtMaxPackets() {
        val packet = dnsPacket()
        repeat(PcapCaptureRules.MAX_CAPTURE_PACKETS + 5) { i ->
            VpnTelemetry.capture(1_000L + i, packet, outbound = true)
        }
        val snap = VpnTelemetry.snapshot()
        assertEquals(PcapCaptureRules.MAX_CAPTURE_PACKETS.toLong(), snap.getValue("capturedPackets"))
        assertEquals(
            PcapCaptureRules.MAX_CAPTURE_PACKETS.toLong(),
            snap.getValue("metadataOnlyPackets"),
        )
    }
}
