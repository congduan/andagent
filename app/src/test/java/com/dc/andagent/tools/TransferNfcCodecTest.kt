package com.dc.andagent.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R81b-②: TransferNfcCodec 纯 JVM 单测（零 android.* 依赖）。 */
class TransferNfcCodecTest {

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

    private fun readJson(vararg records: JsonObject): String = buildJsonObject {
        putJsonArray("records") { records.forEach { add(it) } }
    }.toString()

    private fun mimeRecord(
        payload: String? = null,
        payloadHex: String? = null,
        mime: String = TransferNfcCodec.MIME,
    ): JsonObject = buildJsonObject {
        put("kind", "mime")
        put("mimeType", mime)
        if (payloadHex != null) put("payloadHex", payloadHex)
        if (payload != null) {
            put("payloadText", payload)
            if (payloadHex == null) put("payloadHex", hex(payload.toByteArray(Charsets.UTF_8)))
        }
    }

    private fun assertErr(result: TransferNfcCodec.ParseResult, reason: String) {
        assertTrue("期望 Err($reason)，实际 $result", result is TransferNfcCodec.ParseResult.Err)
        assertEquals(reason, (result as TransferNfcCodec.ParseResult.Err).reason)
    }

    @Test
    fun encodeParseRoundTripWithoutToken() {
        val json = TransferNfcCodec.encodeOffer("  My\u0007 Phone  ", " 192.168.1.5 ", 8978, " 123 456 ")
        assertFalse("无令牌时不应输出 token 字段", json.contains("\"token\""))
        val parsed = TransferNfcCodec.parseOfferJson(json)
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        val offer = (parsed as TransferNfcCodec.ParseResult.Ok).offer
        assertEquals("My Phone", offer.name)
        assertEquals("192.168.1.5", offer.host)
        assertEquals(8978, offer.port)
        assertEquals("123456", offer.code)
        assertNull(offer.token)
    }

    @Test
    fun encodeParseRoundTripWithTokenNormalizesLowercase() {
        val token = "A".repeat(64)
        val json = TransferNfcCodec.encodeOffer("Phone", "10.0.0.8", 9000, "123456", token)
        assertTrue(json.contains("\"token\":\"" + "a".repeat(64) + "\""))
        val parsed = TransferNfcCodec.parseOfferJson(json) as TransferNfcCodec.ParseResult.Ok
        assertEquals("a".repeat(64), parsed.offer.token)
        assertEquals(9000, parsed.offer.port)
    }

    @Test
    fun parseMissingNameFallsBackToAndAgent() {
        val parsed = TransferNfcCodec.parseOfferJson(
            """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":"123456"}""",
        )
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        assertEquals("AndAgent", (parsed as TransferNfcCodec.ParseResult.Ok).offer.name)
    }

    @Test
    fun parseToleratesUnknownFields() {
        val parsed = TransferNfcCodec.parseOfferJson(
            """{"v":1,"proto":"andagent-transfer/1","name":"N","host":"192.168.1.5","port":8978,"code":"123456","future":{"x":1},"pad":true}""",
        )
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        val offer = (parsed as TransferNfcCodec.ParseResult.Ok).offer
        assertEquals("N", offer.name)
        assertEquals("123456", offer.code)
    }

    @Test
    fun parseTokenOnlyIsAccepted() {
        val token = "f".repeat(64)
        val parsed = TransferNfcCodec.parseOfferJson(
            """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"token":"$token"}""",
        )
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        val offer = (parsed as TransferNfcCodec.ParseResult.Ok).offer
        assertEquals(token, offer.token)
        assertEquals("", offer.code)
    }

    @Test
    fun parseRejectsBadJsonAndOversize() {
        assertErr(TransferNfcCodec.parseOfferJson("not json"), "bad_json")
        assertErr(TransferNfcCodec.parseOfferJson("[]"), "bad_json")
        val oversized = """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":"123456","pad":"${"x".repeat(1100)}"}"""
        assertErr(TransferNfcCodec.parseOfferJson(oversized), "payload_too_large")
    }

    @Test
    fun parseRejectsUnsupportedVersionAndProto() {
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":2,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":"123456"}""",
            ),
            "unsupported_version",
        )
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":"123456"}""",
            ),
            "unsupported_version",
        )
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/2","host":"192.168.1.5","port":8978,"code":"123456"}""",
            ),
            "unsupported_proto",
        )
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"host":"192.168.1.5","port":8978,"code":"123456"}""",
            ),
            "unsupported_proto",
        )
    }

    @Test
    fun parseRejectsInvalidPort() {
        for (portJson in listOf("\"8978\"", "1023", "65536", "8978.5", "null", "true")) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":$portJson,"code":"123456"}"""
            assertErr(TransferNfcCodec.parseOfferJson(json), "invalid_port")
        }
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","code":"123456"}""",
            ),
            "invalid_port",
        )
    }

    @Test
    fun parseRejectsInvalidHost() {
        for (host in listOf("", "  ", "1.2.3.4 5", "a/b", "1.2.3.4?", "x#y", "a\u0007b")) {
            val escaped = host.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\u0007", "\\u0007")
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"$escaped","port":8978,"code":"123456"}"""
            assertErr(TransferNfcCodec.parseOfferJson(json), "invalid_host")
        }
        val tooLong = "a".repeat(254)
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/1","host":"$tooLong","port":8978,"code":"123456"}""",
            ),
            "invalid_host",
        )
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/1","host":123,"port":8978,"code":"123456"}""",
            ),
            "invalid_host",
        )
    }

    @Test
    fun parseRejectsHostWithColonAndStillAcceptsIpv4AndHostname() {
        for (host in listOf("1.2.3.4:8978", "fe80::1", "[::1]")) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"$host","port":8978,"code":"123456"}"""
            val result = TransferNfcCodec.parseOfferJson(json)
            assertErr(result, "invalid_host")
            val msg = (result as TransferNfcCodec.ParseResult.Err).message.orEmpty()
            assertTrue("message 应说明不支持 IPv6/带端口: $msg", msg.contains("IPv6") && msg.contains("带端口"))
        }
        for (host in listOf("192.168.1.5", "peer.local", "10.0.0.8")) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"$host","port":8978,"code":"123456"}"""
            val parsed = TransferNfcCodec.parseOfferJson(json)
            assertTrue("合法 host $host 应通过，实际 $parsed", parsed is TransferNfcCodec.ParseResult.Ok)
            assertEquals(host, (parsed as TransferNfcCodec.ParseResult.Ok).offer.host)
        }
    }

    @Test
    fun parseRejectsInvalidCodeAndTokenAndMissingCredential() {
        for (code in listOf("12345", "12345a", "1234567")) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":"$code"}"""
            assertErr(TransferNfcCodec.parseOfferJson(json), "invalid_code")
        }
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":123456}""",
            ),
            "invalid_code",
        )
        for (token in listOf("abc", "a".repeat(63), "g".repeat(64))) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"code":"123456","token":"$token"}"""
            assertErr(TransferNfcCodec.parseOfferJson(json), "invalid_token")
        }
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978,"token":123}""",
            ),
            "invalid_token",
        )
        assertErr(
            TransferNfcCodec.parseOfferJson(
                """{"v":1,"proto":"andagent-transfer/1","host":"192.168.1.5","port":8978}""",
            ),
            "missing_credential",
        )
    }

    @Test
    fun parseReadJsonUsesMimePayloadHexAmongOtherRecords() {
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val textRecord = buildJsonObject { put("kind", "text"); put("text", "hello") }
        val json = readJson(textRecord, mimeRecord(payload = payload))
        val parsed = TransferNfcCodec.parseReadJson(json)
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        val offer = (parsed as TransferNfcCodec.ParseResult.Ok).offer
        assertEquals("Peer", offer.name)
        assertEquals("192.168.1.9", offer.host)
        assertEquals("654321", offer.code)
    }

    @Test
    fun parseReadJsonFallsBackToPayloadTextWhenNoHex() {
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val record = buildJsonObject {
            put("kind", "mime")
            put("mimeType", TransferNfcCodec.MIME)
            put("payloadText", payload)
        }
        val parsed = TransferNfcCodec.parseReadJson(readJson(record))
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        assertEquals("654321", (parsed as TransferNfcCodec.ParseResult.Ok).offer.code)
    }

    @Test
    fun parseReadJsonIgnoresWrongMimeAndReturnsNoOffer() {
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val wrongMime = mimeRecord(payload = payload, mime = "application/other")
        val result = TransferNfcCodec.parseReadJson(readJson(wrongMime))
        assertErr(result, "no_offer")
        assertEquals(
            "该标签不含 andagent 互传配对数据",
            (result as TransferNfcCodec.ParseResult.Err).message,
        )
        assertErr(TransferNfcCodec.parseReadJson("""{"records":[]}"""), "no_offer")
        assertErr(TransferNfcCodec.parseReadJson("{}"), "no_offer")
    }

    @Test
    fun parseReadJsonRejectsBadHexAndTriesNextMatchingRecord() {
        val bad = mimeRecord(payloadHex = "ZZ")
        assertErr(TransferNfcCodec.parseReadJson(readJson(bad)), "bad_payload")

        val odd = mimeRecord(payloadHex = "ABC")
        assertErr(TransferNfcCodec.parseReadJson(readJson(odd)), "bad_payload")

        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val result = TransferNfcCodec.parseReadJson(readJson(bad, mimeRecord(payload = payload)))
        assertTrue(result is TransferNfcCodec.ParseResult.Ok)
        assertEquals("Peer", (result as TransferNfcCodec.ParseResult.Ok).offer.name)
    }

    @Test
    fun parseReadJsonRejectsTruncatedOrOversizedRecord() {
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val truncated = buildJsonObject {
            put("kind", "mime")
            put("mimeType", TransferNfcCodec.MIME)
            put("payloadText", payload + "    ")
            put("payloadTruncated", true)
        }
        assertErr(TransferNfcCodec.parseReadJson(readJson(truncated)), "payload_too_large")

        val oversizedHex = buildJsonObject {
            put("kind", "mime")
            put("mimeType", TransferNfcCodec.MIME)
            put("payloadHex", hex(payload.toByteArray(Charsets.UTF_8)))
            put("size", 2000)
        }
        assertErr(TransferNfcCodec.parseReadJson(readJson(oversizedHex)), "payload_too_large")

        val okAfter = TransferNfcCodec.parseReadJson(
            readJson(truncated, oversizedHex, mimeRecord(payload = payload)),
        )
        assertTrue(okAfter is TransferNfcCodec.ParseResult.Ok)
        assertEquals("Peer", (okAfter as TransferNfcCodec.ParseResult.Ok).offer.name)
    }

    @Test
    fun parseReadJsonReportsReadFailedWhenFailedToConnect() {
        val result = TransferNfcCodec.parseReadJson("""{"failedToConnect":true,"records":[]}""")
        assertErr(result, "read_failed")
        assertTrue((result as TransferNfcCodec.ParseResult.Err).message.orEmpty().contains("重新贴卡"))
        assertErr(TransferNfcCodec.parseReadJson("""{"failedToConnect":false,"records":[]}"""), "no_offer")
    }

    @Test
    fun parseOfferJsonValidatesHostFormats() {
        for (host in listOf(
            "peer@other.local", "[peer]", "bad host", "1.2.3.4.5",
            "256.1.1.1", "01.2.3.4", "-lead.com", "trail-.com",
        )) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"$host","port":8978,"code":"123456"}"""
            assertErr(TransferNfcCodec.parseOfferJson(json), "invalid_host")
        }
        for (host in listOf("peer.local", "a-b.example.com", "192.168.1.5", "10.0.0.8")) {
            val json = """{"v":1,"proto":"andagent-transfer/1","host":"$host","port":8978,"code":"123456"}"""
            val parsed = TransferNfcCodec.parseOfferJson(json)
            assertTrue("合法 host $host 应通过，实际 $parsed", parsed is TransferNfcCodec.ParseResult.Ok)
        }
    }

    @Test
    fun parseReadJsonRejectsOversize() {
        val huge = """{"records":[],"pad":"${"x".repeat(TransferNfcCodec.MAX_READ_JSON_BYTES + 10)}"}"""
        assertErr(TransferNfcCodec.parseReadJson(huge), "payload_too_large")
    }

    @Test
    fun redactTokenOverlapReplacesCaseInsensitiveOccurrences() {
        val token = "a".repeat(64)
        val mask = TransferCodec.maskSecret(token)
        assertEquals(mask, TransferNfcCodec.redactTokenOverlap(token, token))
        assertEquals(mask, TransferNfcCodec.redactTokenOverlap(token.uppercase(), token))
        assertEquals("pre-$mask-post", TransferNfcCodec.redactTokenOverlap("pre-${token.uppercase()}-post", token))
        assertEquals(
            "${mask}x$mask",
            TransferNfcCodec.redactTokenOverlap("${token}x${token.uppercase()}", token),
        )
    }

    @Test
    fun redactTokenOverlapLeavesTextUnchangedWithoutToken() {
        val token = "a".repeat(64)
        val text = "Peer Phone"
        assertEquals(text, TransferNfcCodec.redactTokenOverlap(text, null))
        assertEquals(text, TransferNfcCodec.redactTokenOverlap(text, ""))
        assertEquals(text, TransferNfcCodec.redactTokenOverlap(text, "   "))
        assertEquals(text, TransferNfcCodec.redactTokenOverlap(text, token))
        assertEquals(token, TransferNfcCodec.redactTokenOverlap(token, "b".repeat(64)))
        assertEquals("", TransferNfcCodec.redactTokenOverlap("", token))
    }

    @Test
    fun deriveNicknameProducesValidNickname() {
        assertEquals("peer", TransferNfcCodec.deriveNickname(""))
        assertEquals("peer", TransferNfcCodec.deriveNickname("---"))
        assertEquals("peer", TransferNfcCodec.deriveNickname("张三"))
        assertEquals("My-Phone", TransferNfcCodec.deriveNickname("My Phone\t\u0007"))
        assertEquals("a-b", TransferNfcCodec.deriveNickname("a---b"))
        val long = TransferNfcCodec.deriveNickname("a".repeat(100))
        assertEquals(32, long.length)
        for (input in listOf("", "---", "张三", "My Phone\t\u0007", "a---b", "a".repeat(100), "A_b.c-d")) {
            val nick = TransferNfcCodec.deriveNickname(input)
            assertTrue("$input -> $nick 应为合法昵称", TransferCodec.isValidNickname(nick))
        }
    }
}
