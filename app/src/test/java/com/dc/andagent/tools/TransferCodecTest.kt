package com.dc.andagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch

class TransferCodecTest {

    @Test fun pairingCodeFormatNormalizationAndConstantTimeCompare() {
        val code = TransferCodec.generatePairingCode()
        assertTrue(TransferCodec.isSixDigitCode(code))
        assertEquals(6, code.length)
        assertEquals("123 456", TransferCodec.formatPairingCode("123456"))
        assertEquals("123 456", TransferCodec.formatPairingCode(" 12 34 56 "))
        assertTrue(TransferCodec.verifyPairingCode("123 456", "123456"))
        assertTrue(TransferCodec.verifyPairingCode("  12\t34 56  ", "123 456"))
        assertFalse(TransferCodec.verifyPairingCode("123457", "123456"))
        assertFalse(TransferCodec.verifyPairingCode("12345", "123456"))
        assertFalse(TransferCodec.verifyPairingCode("123456a", "123456"))
        assertTrue(TransferCodec.constantTimeEquals("abcdef", "abcdef"))
        assertFalse(TransferCodec.constantTimeEquals("abcdef", "abcdeG"))
    }

    @Test fun tokenGenerationValidationAndMaskNeverRevealsWholeSecret() {
        val token = TransferCodec.generateToken()
        assertEquals(64, token.length)
        assertTrue(TransferCodec.isValidToken(token))
        assertFalse(TransferCodec.isValidToken(token.uppercase()))
        assertTrue(TransferCodec.verifyToken("  " + token.uppercase() + " ", token))
        // 避免原「末位改成 0」在末位恰为 0 时的 1/16 概率 flake。
        val differentLast = if (token.last() != '0') "0" else "1"
        assertFalse(TransferCodec.verifyToken(token.dropLast(1) + differentLast, token))
        val masked = TransferCodec.maskSecret(token)
        assertEquals(token.take(4) + "…" + token.takeLast(4), masked)
        assertFalse(masked.contains(token))
        assertFalse(masked.contains(token.take(20)))
        assertEquals("****", TransferCodec.maskSecret("123456"))
        assertFalse(TransferCodec.maskSecret("123456").contains("123456"))
    }

    @Test fun sanitizeFileNameCoversTraversalSeparatorsBlankAndLength() {
        assertEquals("passwd", TransferCodec.sanitizeFileName("../../etc/passwd"))
        assertEquals("c.txt", TransferCodec.sanitizeFileName("a/b/c.txt"))
        assertEquals("evil.sh", TransferCodec.sanitizeFileName("..\\..\\evil.sh"))
        assertEquals("file.bin", TransferCodec.sanitizeFileName(""))
        assertEquals("file.bin", TransferCodec.sanitizeFileName("   "))
        assertEquals("file.bin", TransferCodec.sanitizeFileName("."))
        assertEquals("file.bin", TransferCodec.sanitizeFileName(".."))
        assertEquals("file.bin", TransferCodec.sanitizeFileName("///..."))
        assertEquals("ab.txt", TransferCodec.sanitizeFileName("a\u0000b.txt"))
        assertEquals("report", TransferCodec.sanitizeFileName("  report...  "))
        val longName = "x".repeat(300) + ".tar.gz"
        val safe = TransferCodec.sanitizeFileName(longName)
        assertTrue(safe.length <= 128)
        assertTrue(safe.endsWith(".tar.gz"))
        assertEquals("a.txt", TransferCodec.sanitizeFileName("a.txt"))
    }

    @Test fun sanitizeFileNameRejectsDotPartAndReservedNames() {
        val id = "0123456789abcdef"
        assertEquals("file.bin", TransferCodec.sanitizeFileName(".$id.part"))
        assertEquals("file.bin", TransferCodec.sanitizeFileName(".transfer-parts"))
        assertEquals("file.bin", TransferCodec.sanitizeFileName("CON.txt"))
        assertEquals("file.bin", TransferCodec.sanitizeFileName("nul"))
        assertEquals("file.bin", TransferCodec.sanitizeFileName("com1.bin"))
        val dir = Files.createTempDirectory("transfer-dot-part").toFile()
        try {
            assertEquals("file.bin", TransferCodec.uniqueName(dir, ".$id.part").name)
            assertEquals("file.bin", TransferCodec.fileKey(".$id.part", 1L, null).name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun uniqueNameAddsNumberedSuffixOnCollision() {
        val dir = Files.createTempDirectory("transfer-unique").toFile()
        try {
            assertEquals("a.txt", TransferCodec.uniqueName(dir, "a.txt").name)
            File(dir, "a.txt").writeText("first")
            assertEquals("a (1).txt", TransferCodec.uniqueName(dir, "a.txt").name)
            File(dir, "a (1).txt").writeText("second")
            assertEquals("a (2).txt", TransferCodec.uniqueName(dir, "a.txt").name)
            assertEquals("b (1)", TransferCodec.uniqueName(dir.apply { File(this, "b").writeText("x") }, "b").name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun historyJsonRoundTripTruncatesTo50AndDegradesOnCorrupt() {
        val records = (1..60).map { i ->
            TransferCodec.TransferHistoryRecord(
                direction = if (i % 2 == 0) "send" else "receive",
                name = "file-$i.bin",
                bytes = i.toLong(),
                sha256 = if (i % 2 == 0) "a".repeat(64) else null,
                peer = if (i % 2 == 0) "alice" else null,
                status = "ok",
                timestamp = 1_000L + i,
            )
        }
        val encoded = TransferCodec.appendHistory(null, records.first())
        assertEquals(1, TransferCodec.decodeHistory(encoded).size)
        val many = TransferCodec.encodeHistory(records)
        assertEquals(60, TransferCodec.decodeHistory(many).size)
        var truncated: String? = null
        for (r in records) truncated = TransferCodec.appendHistory(truncated, r)
        val decoded = TransferCodec.decodeHistory(truncated)
        assertEquals(50, decoded.size)
        // Latest first, newest record kept.
        assertEquals("file-60.bin", decoded.first().name)
        assertEquals("file-11.bin", decoded.last().name)
        assertEquals(60L, decoded.first().bytes)
        assertEquals("alice", decoded[0].peer)
        assertNull(decoded[1].sha256)
        assertTrue(TransferCodec.decodeHistory("{not json").isEmpty())
        assertTrue(TransferCodec.decodeHistory("null").isEmpty())
        assertTrue(TransferCodec.decodeHistory("[]").isEmpty())
        assertTrue(TransferCodec.decodeHistory("""[{"direction":"send"},42]""").size == 0)
    }

    @Test fun trustRecordCodecToleratesMalformedInput() {
        val peer = TransferCodec.TransferPeer("desk-1", "192.168.1.9", TransferCodec.generateToken(), 123L)
        val decoded = TransferCodec.decodePeer(TransferCodec.encodePeer(peer))
        assertNotNull(decoded)
        assertEquals("desk-1", decoded!!.nickname)
        assertEquals(peer.token, decoded.token)
        assertEquals("peer:desk-1", TransferCodec.peerKey("desk-1"))
        assertNull(TransferCodec.decodePeer(null))
        assertNull(TransferCodec.decodePeer("{broken"))
        assertNull(TransferCodec.decodePeer("""{"nickname":"a","host":"1.2.3.4","token":"short","addedAt":1}"""))
        assertNull(TransferCodec.decodePeer("""{"nickname":"bad name","host":"1.2.3.4","token":"${peer.token}","addedAt":1}"""))
        assertTrue(TransferCodec.isValidNickname("Pixel_8.pro-1"))
        assertFalse(TransferCodec.isValidNickname("bad:name"))
    }

    @Test fun hostPortParsingErrorMappingAndShaStreaming() {
        assertEquals("192.168.1.2" to 8978, TransferCodec.parseHostPort("192.168.1.2"))
        assertEquals("192.168.1.2" to 9999, TransferCodec.parseHostPort("http://192.168.1.2:9999"))
        assertEquals("127.0.0.1" to 1234, TransferCodec.parseHostPort("127.0.0.1:1234"))
        assertTrue(runCatching { TransferCodec.parseHostPort("127.0.0.1:80") }.isFailure)
        assertEquals("bad_auth", TransferCodec.errorReason("""{"ok":false,"reason":"bad_auth"}"""))
        assertTrue(TransferCodec.readableReason(401, """{"ok":false,"reason":"bad_auth"}""").contains("认证失败"))
        val file = File.createTempFile("transfer-sha", ".bin")
        try {
            file.writeBytes("abc".toByteArray())
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", TransferCodec.sha256Hex(file))
        } finally {
            file.delete()
        }
    }

    @Test fun deterministicIdIsStableAndDerivedFromFileKey() {
        val key = TransferCodec.fileKey("dir/photo.bin", 123L, "A".repeat(64))
        val id = TransferCodec.deterministicId(key)
        assertEquals(16, id.length)
        assertTrue(Regex("[0-9a-f]{16}").matches(id))
        assertEquals(id, TransferCodec.deterministicId(TransferCodec.fileKey("photo.bin", 123L, "a".repeat(64))))
        assertNotEquals(id, TransferCodec.deterministicId(key.copy(size = 124L)))
        assertNotEquals(id, TransferCodec.deterministicId(key.copy(name = "other.bin")))
        assertNotEquals(id, TransferCodec.deterministicId(key.copy(sha256 = null)))
    }

    @Test fun readableReasonDropsUnknownReasonAndLeakedSecrets() {
        val r = TransferCodec.readableReason(401, """{"ok":false,"reason":"token:0123456789abcdef","message":"leaked"}""")
        assertEquals("http_401: 传输失败（http_401）", r)
        assertFalse(r.contains("token:"))
        assertTrue(TransferCodec.readableReason(422, """{"ok":false,"reason":"size_mismatch"}""").contains("已丢弃该临时文件"))
    }

    private class MemoryStore : TransferStore {
        private val map = Collections.synchronizedMap(mutableMapOf<String, String>())
        override fun readJson(key: String): String? = map[key]
        override fun writeJson(key: String, value: String) { map[key] = value }
        override fun deleteJson(key: String) { map.remove(key) }
    }

    @Test fun concurrentHistoryAppendsDoNotLoseRecords() {
        val store = MemoryStore()
        val threads = 8
        val perThread = 5 // 40 < MAX_HISTORY(50)，确保每条并发写入都保留
        val start = CountDownLatch(1)
        val workers = (1..threads).map { t ->
            Thread {
                start.await()
                repeat(perThread) { i ->
                    TransferCodec.appendHistoryTx(
                        store,
                        TransferCodec.TransferHistoryRecord("send", "f-$t-$i.bin", 1L, null, null, "ok", 1_000L + i),
                        KvStore.MAX_VALUE_BYTES - 1024,
                    )
                }
            }.apply { isDaemon = true }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(10_000L) }
        assertEquals(threads * perThread, TransferCodec.decodeHistory(store.readJson(TransferCodec.KEY_HISTORY)).size)
        assertEquals(threads * perThread, TransferCodec.clearHistoryTx(store))
        assertEquals(0, TransferCodec.decodeHistory(store.readJson(TransferCodec.KEY_HISTORY)).size)
    }

    @Test fun concurrentTokenResolveReturnsSameToken() {
        val store = MemoryStore()
        val threads = 8
        val start = CountDownLatch(1)
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        val workers = (1..threads).map {
            Thread {
                start.await()
                tokens += TransferCodec.resolveTokenTx(
                    store,
                    { TransferCodec.generateToken() },
                    { TransferCodec.isValidToken(it) },
                )
            }.apply { isDaemon = true }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(10_000L) }
        assertEquals(threads, tokens.size)
        assertEquals(1, tokens.distinct().size)
        assertTrue(TransferCodec.isValidToken(tokens.first()))
    }
}
