package com.dc.andagent.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class PcapCaptureRulesTest {

    private fun ipv4(
        length: Int,
        ihlWords: Int = 5,
        proto: Int = 17,
        version: Int = 4,
    ): ByteArray = ByteArray(length).also { buf ->
        if (length > 0) buf[0] = ((version shl 4) or (ihlWords and 0x0F)).toByte()
        if (length > 9) buf[9] = proto.toByte()
    }

    @Test
    fun standardIpv4UdpKeepsThroughUdpHeader() {
        assertEquals(28, PcapCaptureRules.headerLength(ipv4(60), 60))
    }

    @Test
    fun ipv4OptionsExtendRetainedHeader() {
        assertEquals(32, PcapCaptureRules.headerLength(ipv4(60, ihlWords = 6), 60))
    }

    @Test
    fun shortUdpPacketNeverExceedsLength() {
        assertEquals(24, PcapCaptureRules.headerLength(ipv4(24), 24))
    }

    @Test
    fun nonIpv4FallsBackToTwentyEight() {
        assertEquals(28, PcapCaptureRules.headerLength(ipv4(60, version = 6), 60))
        assertEquals(10, PcapCaptureRules.headerLength(ipv4(10, version = 6), 10))
    }

    @Test
    fun lengthBelowMinimumFallsBackSafely() {
        assertEquals(12, PcapCaptureRules.headerLength(ipv4(12), 12))
        assertEquals(0, PcapCaptureRules.headerLength(ByteArray(0), 0))
    }

    @Test
    fun nonUdpIpv4KeepsOnlyIpHeader() {
        assertEquals(20, PcapCaptureRules.headerLength(ipv4(60, proto = 6), 60))
    }

    @Test
    fun invalidIhlFallsBackSafely() {
        assertEquals(28, PcapCaptureRules.headerLength(ipv4(60, ihlWords = 3), 60))
    }

    @Test
    fun resultAlwaysWithinLengthBounds() {
        val cases = listOf(0, 1, 12, 19, 20, 24, 27, 28, 29, 60)
        for (len in cases) {
            for (version in listOf(4, 6)) {
                for (proto in listOf(6, 17)) {
                    val buf = ipv4(len, version = version, proto = proto)
                    val kept = PcapCaptureRules.headerLength(buf, len)
                    assertEquals("len=$len v=$version p=$proto", kept in 0..len, true)
                }
            }
        }
    }
}
