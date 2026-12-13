package com.dc.andagent.tools

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class CanonPtpToolsTest {
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
    private fun be32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun cat(vararg parts: ByteArray) = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
    private fun ptpString(s: String): ByteArray = cat(byteArrayOf((s.length + 1).toByte()), (s + "\u0000").toByteArray(Charsets.UTF_16LE))
    private fun array(vararg values: Int) = cat(le32(values.size.toLong()), *values.map { le16(it) }.toTypedArray())
    private fun deviceInfo(vendor: Long = 0xB): ByteArray = cat(le16(100), le32(vendor), le16(100), ptpString("Canon"), le16(0), array(0x9114, 0x9115, 0x9116), array(), array(), array(), array(), ptpString("Canon"), ptpString("Canon EOS 1300D"), ptpString("1.0.0"), ptpString("12345"))
    private fun event(code: Long, dpc: Long? = null, value: ByteArray = byteArrayOf()): ByteArray = cat(be32((8 + (if (dpc == null) 0 else 4 + value.size)).toLong()), be32(code), if (dpc == null) byteArrayOf() else cat(be32(dpc), value))
    private fun eventSet(): ByteArray = cat(event(0xC101), event(0xC189, 0xD1AC, be32(1240)), event(0))
    private class Fake(private val packet: Int = 64) : PtpTransport {
        val writes = mutableListOf<PtpContainer>()
        val reads = ArrayDeque<ByteArray>()
        fun enqueue(bytes: ByteArray) { bytes.asList().chunked(packet).forEach { chunk -> reads.addLast(chunk.toByteArray()) } }
        override fun write(bytes: ByteArray): Boolean { writes += decodePtpContainer(bytes); return true }
        override fun read(max: Int, timeoutMs: Int): ByteArray? = reads.removeFirstOrNull()?.also { assertTrue(it.size <= max) }
    }
    private fun response(tid: Long) = encodePtpContainer(PtpContainer(3, 0x2001, tid))
    private fun data(code: Int, tid: Long, payload: ByteArray) = encodePtpContainer(PtpContainer(2, code, tid, payload = payload))
    private fun script(fake: Fake, events: List<ByteArray>, vendor: Long = 0xB) {
        fake.enqueue(data(0x1001, 0, deviceInfo(vendor))); fake.enqueue(response(0))
        if (vendor != 0xBL) return
        fake.enqueue(response(0)); fake.enqueue(response(1)); fake.enqueue(response(2))
        events.forEachIndexed { i, bytes -> fake.enqueue(data(0x9116, (3 + i).toLong(), bytes)); fake.enqueue(response((3 + i).toLong())) }
        fake.enqueue(response((3 + events.size).toLong())) // CloseSession
    }
    @Test fun containerRoundTrip() {
        val c = PtpContainer(1, 0x9114, 0x12345678, listOf(0x11223344, 0xAABBCCDD))
        val bytes = encodePtpContainer(c)
        assertEquals(20L, readU32LE(bytes, 0)); assertEquals(1, readU16LE(bytes, 4))
        assertEquals(0x9114, readU16LE(bytes, 6)); assertEquals(0x12345678L, readU32LE(bytes, 8))
        val decoded = decodePtpContainer(bytes)
        assertEquals(c.type, decoded.type); assertEquals(c.code, decoded.code)
        assertEquals(c.transaction, decoded.transaction); assertEquals(c.params, decoded.params)
        assertEquals(0x44, bytes[12].toInt() and 255)
    }
    @Test fun shutterFromEventReplay() {
        val fake = Fake(); script(fake, listOf(eventSet()))
        val result = CanonEosClient(fake, 64).readShutter()
        assertEquals(1240L, result.shutterCount); assertEquals("Canon EOS 1300D", result.model)
        assertEquals("12345", result.serial); assertEquals("1.0.0", result.firmware)
        assertEquals(1, result.eventsScanned); assertEquals(listOf(0x1001, 0x1002, 0x9114, 0x9115, 0x9116, 0x1003), fake.writes.map { it.code })
        assertEquals(listOf(0L, 0L, 1L, 2L, 3L, 4L), fake.writes.map { it.transaction })
    }
    @Test fun truncatedEventsKeepValidPrefix() {
        val valid = cat(be32(10), be32(0xC101), byteArrayOf(0x12, 0x34))
        val events = parseEosEvents(cat(valid, be32(100), be32(0xC189), byteArrayOf(1)))
        assertEquals(1, events.size); assertEquals(0xC101L, events.single().code)
        assertArrayEquals(byteArrayOf(0x12, 0x34), events.single().value)
    }
    @Test fun emptyEventsFailClearlyAfterSixRounds() {
        val fake = Fake(); script(fake, List(6) { event(0) })
        val error = assertThrows(PtpStageException::class.java) { CanonEosClient(fake, 64).readShutter() }
        assertEquals("属性缺失", error.stage); assertTrue(error.message!!.contains("6 轮"))
        assertEquals(6, fake.writes.count { it.code == 0x9116 })
    }
    @Test fun nonCanonVendorIsRejected() {
        val fake = Fake(); script(fake, emptyList(), 0x00000006)
        val error = assertThrows(PtpStageException::class.java) { CanonEosClient(fake, 64).readShutter() }
        assertTrue(error.message!!.contains("非 PTP/EOS 模式"))
    }
    @Test fun unknownLengthDataPhase() {
        val fake = Fake()
        val payload = eventSet()
        fake.enqueue(data(0x1001, 0, deviceInfo())); fake.enqueue(response(0))
        fake.enqueue(response(0)); fake.enqueue(response(1)); fake.enqueue(response(2))
        val unknownAt3 = cat(le32(0xFFFF_FFFFL), le16(2), le16(0x9116), le32(3), payload)
        fake.enqueue(unknownAt3); fake.enqueue(response(3)); fake.enqueue(response(4))
        assertEquals(1240L, CanonEosClient(fake, 64).readShutter().shutterCount)
    }
    @Test fun boundsChecksUseDomainException() {
        assertThrows(PtpProtocolException::class.java) { readU32BE(byteArrayOf(1), 0) }
        assertThrows(PtpProtocolException::class.java) { readU16LE(byteArrayOf(1), 0) }
        assertThrows(PtpProtocolException::class.java) { readU16BE(byteArrayOf(1), 0) }
        assertThrows(PtpProtocolException::class.java) { decodePtpContainer(byteArrayOf(1)) }
    }
}
