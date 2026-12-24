package com.dc.andagent.tools

import android.nfc.NdefRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R81b-②: buildNfcRecordJson 的 MIME 记录序列化测试（仅互传 MIME 大 payload 截断）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NfcMimeJsonTest {

    private fun mimeRecord(mime: String, payload: ByteArray): NdefRecord =
        NdefRecord(NdefRecord.TNF_MIME_MEDIA, mime.toByteArray(Charsets.US_ASCII), ByteArray(0), payload)

    private fun build(mime: String, payload: ByteArray): JsonObject =
        Json.parseToJsonElement(buildNfcRecordJson(mimeRecord(mime, payload)).toString()) as JsonObject

    @Test
    fun nonTransferMimeKeepsFullPayloadHexWithoutTruncatedFlag() {
        val payload = ByteArray(2000) { (it % 251).toByte() }
        val json = build("application/pdf", payload)
        assertEquals("application/pdf", json["mimeType"]!!.jsonPrimitive.content)
        assertEquals(2000, json["size"]!!.jsonPrimitive.int)
        val hex = json["payloadHex"]!!.jsonPrimitive.content
        assertEquals(4000, hex.length)
        assertFalse(json.containsKey("payloadTruncated"))
    }

    @Test
    fun transferMimeOversizeIsTruncatedWithoutHex() {
        val payload = ByteArray(2000) { 'a'.code.toByte() }
        val json = build(TransferNfcCodec.MIME, payload)
        assertEquals(2000, json["size"]!!.jsonPrimitive.int)
        assertTrue(json["payloadTruncated"]!!.jsonPrimitive.boolean)
        assertFalse(json.containsKey("payloadHex"))
    }

    @Test
    fun transferMimeSmallKeepsPayloadHex() {
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val json = build(TransferNfcCodec.MIME, payload.toByteArray(Charsets.UTF_8))
        assertFalse(json.containsKey("payloadTruncated"))
        assertTrue(json.containsKey("payloadHex"))
        assertEquals(payload.toByteArray(Charsets.UTF_8).size * 2, json["payloadHex"]!!.jsonPrimitive.content.length)
    }
}
