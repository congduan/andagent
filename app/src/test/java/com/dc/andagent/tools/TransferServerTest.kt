package com.dc.andagent.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransferServerTest {

    private class MemoryStore : TransferStore {
        private val map = ConcurrentHashMap<String, String>()
        override fun readJson(key: String): String? = map[key]
        override fun writeJson(key: String, value: String) { map[key] = value }
        override fun deleteJson(key: String) { map.remove(key) }
        override fun keys(prefix: String): List<String> = map.keys.filter { it.startsWith(prefix) }.sorted()
    }

    private data class Reply(val code: Int, val body: String, val json: JsonObject)

    private class Fixture(
        var now: Long = 1_000_000L,
        requireConfirm: Boolean = true,
        maxFileBytes: Long = 64 * 1024,
        var freeSpace: Long = Long.MAX_VALUE,
        configure: (TransferServer) -> Unit = {},
    ) : AutoCloseable {
        val dir: File = Files.createTempDirectory("andagent-transfer-e2e").toFile()
        val history = Collections.synchronizedList(mutableListOf<TransferHistoryRecord>())
        val server = TransferServer(
            dir,
            clock = { now },
            onHistory = { history.add(it) },
            usableSpace = { if (freeSpace == Long.MAX_VALUE) dir.usableSpace else freeSpace },
        ).apply {
            deviceName = "TestPhone"
            this.requireConfirm = requireConfirm
            this.maxFileBytes = maxFileBytes
            selfToken = TEST_TOKEN
            pairingCode = "123456"
            configure(this)
        }
        val port: Int = server.start(0)
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        fun req(method: String, path: String, auth: String? = null, body: ByteArray? = null): Reply {
            val builder = Request.Builder().url("http://127.0.0.1:$port$path")
            if (auth != null) builder.header(TransferCodec.AUTH_HEADER, auth)
            val requestBody = if (method == "GET" || method == "HEAD") null
            else RequestBody.create(null, body ?: ByteArray(0))
            builder.method(method, requestBody)
            http.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                return Reply(response.code, text, TransferCodec.parseJsonObject(text))
            }
        }

        /** 以指定源 IP 发送原始 HTTP 请求，用于验证跨主体状态绑定。 */
        fun reqFrom(
            sourceIp: String,
            method: String,
            path: String,
            auth: String? = null,
            body: ByteArray? = null,
        ): Reply {
            Socket().use { socket ->
                socket.bind(InetSocketAddress(InetAddress.getByName(sourceIp), 0))
                socket.connect(InetSocketAddress("127.0.0.1", port), 5000)
                socket.soTimeout = 5000
                val head = "$method $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                    (if (auth != null) "${TransferCodec.AUTH_HEADER}: $auth\r\n" else "") +
                    (if (method != "GET" && method != "HEAD") "Content-Length: ${body?.size ?: 0}\r\n" else "") +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
                if (body != null && method != "GET" && method != "HEAD") socket.getOutputStream().write(body)
                socket.getOutputStream().flush()
                val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val code = reader.readLine()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: -1
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val text = buildString {
                    while (true) {
                        val line = reader.readLine() ?: break
                        append(line)
                    }
                }
                return Reply(code, text, TransferCodec.parseJsonObject(text))
            }
        }

        fun prepare(
            name: String,
            size: Long,
            sha: String? = null,
            auth: String? = CODE_AUTH,
        ): Reply {
            val body = buildJsonObject {
                put("name", name)
                put("size", size)
                if (sha != null) put("sha256", sha)
            }.toString()
            return req("POST", "/v1/prepare", auth, body.toByteArray(Charsets.UTF_8))
        }

        fun data(id: String, offset: Long, bytes: ByteArray, auth: String = CODE_AUTH): Reply =
            req("POST", "/v1/data?id=$id&offset=$offset", auth, bytes)

        fun complete(id: String, auth: String = CODE_AUTH): Reply =
            req("POST", "/v1/complete?id=$id", auth)

        fun status(id: String, auth: String = CODE_AUTH): Reply =
            req("GET", "/v1/status?id=$id", auth)

        override fun close() {
            server.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    companion object {
        val TEST_TOKEN: String = "0123456789abcdef".repeat(4)
        const val CODE_AUTH = "code:123 456"
        val TOKEN_AUTH = "token:$TEST_TOKEN"
        val EMPTY_SHA = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

        fun rawRequest(port: Int, head: String): String {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
                socket.getOutputStream().flush()
                return socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).use { it.readLine() ?: "" }
            }
        }
    }

    @Test fun pingIsUnauthenticatedAndLeaksNoSecretsAndRoutesAreStrict() {
        Fixture().use { f ->
            val ping = f.req("GET", "/v1/ping")
            assertEquals(200, ping.code)
            assertEquals(true, ping.json["ok"]?.toString()?.toBoolean())
            assertEquals(TransferCodec.PROTO, TransferCodec.stringField(ping.json, "proto"))
            assertEquals("TestPhone", TransferCodec.stringField(ping.json, "name"))
            assertEquals(true, TransferCodec.boolField(ping.json, "requireConfirm"))
            for (secret in listOf("123456", TEST_TOKEN, f.dir.absolutePath, "token", "code", "urls")) {
                assertFalse("ping leaked $secret", ping.body.contains(secret, ignoreCase = true))
            }
            assertEquals(404, f.req("GET", "/v1/nope").code)
            assertEquals(405, f.req("GET", "/v1/prepare").code)
            assertEquals(405, f.req("POST", "/v1/ping").code)
        }
    }

    @Test fun missingAndWrongAuthReturn401AndSixthFailureTriggersRateLimit() {
        Fixture().use { f ->
            assertEquals("bad_auth", TransferCodec.stringField(f.prepare("a.bin", 1, auth = null).json, "reason"))
            // 1st failure above + 4 more = 5 failures triggers the 60s lock; 6th attempt gets 429.
            for (i in 1..4) {
                val r = f.prepare("a.bin", 1, auth = if (i % 2 == 0) "code:999999" else "token:" + "f".repeat(64))
                assertEquals("attempt $i", 401, r.code)
                assertEquals("bad_auth", TransferCodec.stringField(r.json, "reason"))
            }
            val limited = f.prepare("a.bin", 1, auth = "code:000000")
            assertEquals(429, limited.code)
            assertEquals("too_many_attempts", TransferCodec.stringField(limited.json, "reason"))
            assertEquals(60_000L, TransferCodec.longField(limited.json, "retryAfterMs"))
            f.now += 30_000L
            val stillLimited = f.prepare("a.bin", 1, auth = CODE_AUTH)
            assertEquals(429, stillLimited.code)
            assertEquals(30_000L, TransferCodec.longField(stillLimited.json, "retryAfterMs"))
            f.now += 30_001L
            assertEquals(401, f.prepare("a.bin", 1, auth = "code:000000").code)
            assertEquals(200, f.prepare("a.bin", 1, auth = CODE_AUTH).code)
        }
    }

    @Test fun successfulAuthClearsFailureCounter() {
        Fixture().use { f ->
            repeat(4) { assertEquals(401, f.prepare("a.bin", 1, auth = "code:000000").code) }
            assertEquals(200, f.prepare("a.bin", 1, auth = CODE_AUTH).code)
            assertEquals(401, f.prepare("b.bin", 1, auth = "code:000000").code)
            assertEquals(401, f.prepare("b.bin", 1, auth = "code:000000").code)
            assertEquals(200, f.prepare("b.bin", 1, auth = CODE_AUTH).code)
        }
    }

    @Test fun pendingAcceptChainLandsBytesShaAndReceiveHistory() {
        Fixture().use { f ->
            val payload = ("hello R81a\n" + "0123456789".repeat(12)).toByteArray(Charsets.UTF_8)
            val sha = shaOf(payload)
            val prep = f.prepare("photo.bin", payload.size.toLong(), sha)
            assertEquals(200, prep.code)
            assertEquals("pending", TransferCodec.stringField(prep.json, "status"))
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(16, id.length)
            assertEquals(0L, TransferCodec.longField(prep.json, "resumeOffset"))
            assertEquals("photo.bin", TransferCodec.stringField(prep.json, "name"))
            assertEquals("pending", TransferCodec.stringField(f.status(id).json, "status"))
            assertEquals(1, f.server.pendingList().size)

            assertTrue(f.server.accept(id))
            assertEquals("ready", TransferCodec.stringField(f.status(id).json, "status"))
            assertFalse(f.server.accept(id)) // already ready; no second pending
            val dataReply = f.data(id, 0L, payload)
            assertEquals(200, dataReply.code)
            assertEquals(payload.size.toLong(), TransferCodec.longField(dataReply.json, "received"))
            val done = f.complete(id)
            assertEquals(200, done.code)
            assertEquals(payload.size.toLong(), TransferCodec.longField(done.json, "bytes"))
            assertEquals(sha, TransferCodec.stringField(done.json, "sha256"))
            assertEquals(true, TransferCodec.boolField(done.json, "shaVerified"))
            assertEquals("photo.bin", TransferCodec.stringField(done.json, "name"))

            val landed = File(f.dir, "photo.bin")
            assertTrue(landed.isFile)
            assertEquals(payload.toList(), landed.readBytes().toList())
            assertEquals("done", TransferCodec.stringField(f.status(id).json, "status"))
            assertEquals(1, f.history.size)
            val record = f.history.first()
            assertEquals("receive", record.direction)
            assertEquals("photo.bin", record.name)
            assertEquals(payload.size.toLong(), record.bytes)
            assertEquals(sha, record.sha256)
            assertFalse(f.server.partFileForTest(id).exists())
        }
    }

    @Test fun rejectRemembersKeyForFiveMinutesAndUnknownIdsFail() {
        Fixture().use { f ->
            val prep = f.prepare("doc.txt", 3L)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertTrue(f.server.reject(id))
            assertEquals("rejected", TransferCodec.stringField(f.status(id).json, "status"))
            val again = f.prepare("doc.txt", 3L)
            assertEquals(403, again.code)
            assertEquals("rejected", TransferCodec.stringField(again.json, "reason"))
            assertFalse(f.server.accept("does-not-exist"))
            assertFalse(f.server.reject("does-not-exist"))
            f.now += TransferCodec.REJECT_TTL_MS + 1L
            assertEquals(200, f.prepare("doc.txt", 3L).code)
        }
    }

    @Test fun requireConfirmFalseAndTokenAuthGoStraightToReady() {
        Fixture(requireConfirm = false).use { f ->
            assertEquals("ready", TransferCodec.stringField(f.prepare("a.bin", 4L).json, "status"))
        }
        Fixture(requireConfirm = true).use { f ->
            val r = f.prepare("a.bin", 4L, auth = TOKEN_AUTH)
            assertEquals("ready", TransferCodec.stringField(r.json, "status"))
        }
    }

    @Test fun abortedDataKeepsPartAndPrepareResumesFromPersistedOffset() {
        Fixture().use { f ->
            val payload = ByteArray(200) { (it * 7).toByte() }
            val sha = shaOf(payload)
            val prep = f.prepare("resume.bin", payload.size.toLong(), sha, TOKEN_AUTH)
            assertEquals("ready", TransferCodec.stringField(prep.json, "status"))
            val id = TransferCodec.stringField(prep.json, "id")!!
            // Send one complete 80-byte data chunk, then disconnect without complete().
            val head = "POST /v1/data?id=$id&offset=0 HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                "${TransferCodec.AUTH_HEADER}: $TOKEN_AUTH\r\nContent-Length: 80\r\n\r\n"
            Socket("127.0.0.1", f.port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
                socket.getOutputStream().write(payload.copyOfRange(0, 80))
                socket.getOutputStream().flush()
                // Read the 200 response so the write is fully flushed before closing.
                socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).use { it.readLine() }
            }
            val part = f.server.partFileForTest(id)
            assertTrue(part.isFile)
            assertEquals(80L, part.length())
            val resume = part.length()
            assertTrue(f.history.isEmpty())

            val again = f.prepare("resume.bin", payload.size.toLong(), sha, TOKEN_AUTH)
            assertEquals(200, again.code)
            assertEquals(id, TransferCodec.stringField(again.json, "id"))
            assertEquals(resume, TransferCodec.longField(again.json, "resumeOffset"))
            assertEquals(200, f.data(id, resume, payload.copyOfRange(resume.toInt(), 200), TOKEN_AUTH).code)
            val done = f.complete(id, TOKEN_AUTH)
            assertEquals(200, done.code)
            assertEquals(sha, TransferCodec.stringField(done.json, "sha256"))
            assertEquals(payload.toList(), File(f.dir, "resume.bin").readBytes().toList())
            assertEquals(1, f.history.size)
        }
    }

    @Test fun completeSizeMismatchDeletesPartAndWritesNoHistory() {
        Fixture().use { f ->
            val payload = ByteArray(200) { (it * 7).toByte() }
            val sha = shaOf(payload)
            val prep = f.prepare("badsize.bin", payload.size.toLong(), sha, TOKEN_AUTH)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(200, f.data(id, 0L, payload.copyOfRange(0, 80), TOKEN_AUTH).code)
            val short = f.complete(id, TOKEN_AUTH)
            assertEquals(422, short.code)
            assertEquals("size_mismatch", TransferCodec.stringField(short.json, "reason"))
            assertEquals(payload.size.toLong(), TransferCodec.longField(short.json, "expected"))
            assertEquals(80L, TransferCodec.longField(short.json, "actual"))
            assertFalse("短 part 必须删除", f.server.partFileForTest(id).exists())
            assertTrue(f.history.isEmpty())
            assertEquals("unknown", TransferCodec.stringField(f.status(id, TOKEN_AUTH).json, "status"))

            // Oversized part is likewise discarded (write corrupt part directly).
            val prep2 = f.prepare("oversize.bin", 10L, null, TOKEN_AUTH)
            val id2 = TransferCodec.stringField(prep2.json, "id")!!
            File(f.server.partsDirForTest(), "$id2.part").writeBytes(ByteArray(20))
            val oversized = f.complete(id2, TOKEN_AUTH)
            assertEquals(422, oversized.code)
            assertEquals("size_mismatch", TransferCodec.stringField(oversized.json, "reason"))
            assertEquals(20L, TransferCodec.longField(oversized.json, "actual"))
            assertFalse(File(f.server.partsDirForTest(), "$id2.part").exists())
            assertTrue(f.history.isEmpty())
            assertEquals("unknown", TransferCodec.stringField(f.status(id2, TOKEN_AUTH).json, "status"))
        }
    }

    @Test fun shaMismatchReturns422DeletesPartAndWritesNoHistory() {
        Fixture().use { f ->
            val payload = ByteArray(100) { 0x42 }
            val wrongSha = shaOf(ByteArray(100) { 0x43 })
            val prep = f.prepare("bad.bin", payload.size.toLong(), wrongSha, TOKEN_AUTH)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(200, f.data(id, 0L, payload, TOKEN_AUTH).code)
            val done = f.complete(id, TOKEN_AUTH)
            assertEquals(422, done.code)
            assertEquals("sha256_mismatch", TransferCodec.stringField(done.json, "reason"))
            assertEquals(wrongSha, TransferCodec.stringField(done.json, "expected"))
            assertFalse(File(f.dir, "bad.bin").exists())
            assertFalse(f.server.partFileForTest(id).exists())
            assertTrue(f.history.isEmpty())
        }
    }

    @Test fun offsetMismatchReturns409WithExpectedAndMissingContentLength411() {
        Fixture().use { f ->
            val prep = f.prepare("off.bin", 50L, null, TOKEN_AUTH)
            val id = TransferCodec.stringField(prep.json, "id")!!
            val mismatch = f.data(id, 1L, ByteArray(5), TOKEN_AUTH)
            assertEquals(409, mismatch.code)
            assertEquals("offset_mismatch", TransferCodec.stringField(mismatch.json, "reason"))
            assertEquals(0L, TransferCodec.longField(mismatch.json, "expected"))
            val noLen = rawRequest(
                f.port,
                "POST /v1/data?id=$id&offset=0 HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                    "${TransferCodec.AUTH_HEADER}: $TOKEN_AUTH\r\n\r\n",
            )
            assertTrue(noLen.startsWith("HTTP/1.1 411"))
        }
    }

    @Test fun maxFileBytesAndSmallLimitAreEnforced() {
        Fixture(maxFileBytes = 1024L).use { f ->
            val tooBig = f.prepare("big.bin", 1025L, null, TOKEN_AUTH)
            assertEquals(413, tooBig.code)
            assertEquals("too_large", TransferCodec.stringField(tooBig.json, "reason"))
            val ok = f.prepare("ok.bin", 1024L, null, TOKEN_AUTH)
            assertEquals(200, ok.code)
            assertEquals(1024L, TransferCodec.longField(ok.json, "maxBytes"))
            val id = TransferCodec.stringField(ok.json, "id")!!
            assertEquals(413, f.data(id, 0L, ByteArray(1025), TOKEN_AUTH).code)
            assertEquals(0L, f.server.partFileForTest(id).length())
        }
    }

    @Test fun zeroByteFileSucceeds() {
        Fixture().use { f ->
            val prep = f.prepare("empty.bin", 0L, EMPTY_SHA, TOKEN_AUTH)
            assertEquals("ready", TransferCodec.stringField(prep.json, "status"))
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(200, f.data(id, 0L, ByteArray(0), TOKEN_AUTH).code)
            val done = f.complete(id, TOKEN_AUTH)
            assertEquals(200, done.code)
            assertEquals(0L, TransferCodec.longField(done.json, "bytes"))
            assertEquals(true, TransferCodec.boolField(done.json, "shaVerified"))
            assertEquals(0L, File(f.dir, "empty.bin").length())
            assertEquals(1, f.history.size)
        }
    }

    @Test fun traversalNameIsSanitizedOnDiskAndCollisionGetsSuffix() {
        Fixture().use { f ->
            for (expected in listOf("evil.sh", "evil (1).sh")) {
                val prep = f.prepare("../evil.sh", 3L, null, TOKEN_AUTH)
                assertEquals("evil.sh", TransferCodec.stringField(prep.json, "name"))
                val id = TransferCodec.stringField(prep.json, "id")!!
                assertEquals(200, f.data(id, 0L, "abc".toByteArray(), TOKEN_AUTH).code)
                assertEquals(expected, TransferCodec.stringField(f.complete(id, TOKEN_AUTH).json, "name"))
                assertEquals("abc", File(f.dir, expected).readText())
            }
            assertFalse(File(f.dir.parentFile, "evil.sh").exists())
        }
    }

    @Test fun unknownIdReturns404AndStatusReportsUnknown() {
        Fixture().use { f ->
            assertEquals(404, f.data("deadbeefdeadbeef", 0L, ByteArray(1), TOKEN_AUTH).code)
            assertEquals(404, f.complete("deadbeefdeadbeef", TOKEN_AUTH).code)
            assertEquals("unknown", TransferCodec.stringField(f.status("deadbeefdeadbeef", TOKEN_AUTH).json, "status"))
        }
    }

    @Test fun oversizedHeadersReturn400AndAcceptLoopSurvives() {
        Fixture().use { f ->
            val tooManyBytes = "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pad: " + "a".repeat(9000) + "\r\n\r\n"
            assertTrue(rawRequest(f.port, tooManyBytes).startsWith("HTTP/1.1 400"))
            val tooManyLines = "GET /v1/ping HTTP/1.1\r\n" + "X-L: 1\r\n".repeat(80) + "\r\n"
            assertTrue(rawRequest(f.port, tooManyLines).startsWith("HTTP/1.1 400"))
            assertEquals(200, f.req("GET", "/v1/ping").code)
        }
    }

    @Test fun stopClosesPortAndLeavesProcessAlive() {
        val f = Fixture()
        val port = f.port
        assertEquals(200, f.req("GET", "/v1/ping").code)
        f.server.stop()
        assertFalse(f.server.isRunning)
        try {
            Socket("127.0.0.1", port).use { fail("stopped port should refuse connections") }
        } catch (_: ConnectException) {
            // expected
        }
        try {
            f.req("GET", "/v1/ping")
            fail("stopped port should not answer")
        } catch (_: Exception) {
            // expected
        }
        f.close()
    }

    @Test fun clientHappyPathSendsAndVerifies() {
        Fixture(requireConfirm = false).use { f ->
            val payload = ByteArray(4096) { (it % 251).toByte() }
            val file = File.createTempFile("client-happy", ".bin")
            try {
                file.writeBytes(payload)
                val result = TransferClient().send(file, "127.0.0.1", f.port, TOKEN_AUTH)
                assertTrue("result=${result.displayReason}", result.ok)
                assertEquals(payload.size.toLong(), result.bytes)
                assertEquals(shaOf(payload), result.sha256)
                assertEquals(0L, result.resumedFrom)
                assertEquals(true, result.shaVerified)
                assertEquals(file.name, result.name)
                assertEquals(payload.toList(), File(f.dir, file.name).readBytes().toList())
                assertEquals(1, f.history.size)
                assertEquals("receive", f.history.first().direction)
            } finally {
                file.delete()
            }
        }
    }

    @Test fun clientResumesFromNonZeroOffset() {
        Fixture(requireConfirm = false).use { f ->
            val payload = ByteArray(4096) { (it * 3).toByte() }
            val file = File.createTempFile("client-resume", ".bin")
            try {
                file.writeBytes(payload)
                val sha = shaOf(payload)
                val prep = f.prepare(file.name, payload.size.toLong(), sha, TOKEN_AUTH)
                val id = TransferCodec.stringField(prep.json, "id")!!
                assertEquals(200, f.data(id, 0L, payload.copyOfRange(0, 1024), TOKEN_AUTH).code)

                val result = TransferClient().send(file, "127.0.0.1", f.port, TOKEN_AUTH)
                assertTrue("result=${result.displayReason}", result.ok)
                assertEquals(1024L, result.resumedFrom)
                assertEquals(payload.size.toLong(), result.bytes)
                assertEquals(payload.toList(), File(f.dir, file.name).readBytes().toList())
            } finally {
                file.delete()
            }
        }
    }

    @Test fun clientPendingTimeoutDoesNotReportSuccess() {
        Fixture(requireConfirm = true).use { f ->
            val file = File.createTempFile("client-pending", ".bin")
            try {
                file.writeText("needs acceptance")
                val result = TransferClient().send(file, "127.0.0.1", f.port, CODE_AUTH, waitConfirmMs = 0L)
                assertFalse(result.ok)
                assertEquals("pending_timeout", result.reason)
                assertTrue(result.displayReason.contains("transfer_accept"))
                assertEquals(1, f.server.pendingList().size)
                assertTrue(f.history.isEmpty())
                // Accept the pending transfer and re-send: now it succeeds.
                assertTrue(f.server.accept(f.server.pendingList().first().id))
                val retry = TransferClient().send(file, "127.0.0.1", f.port, CODE_AUTH, waitConfirmMs = 0L)
                assertTrue("retry=${retry.displayReason}", retry.ok)
            } finally {
                file.delete()
            }
        }
    }

    @Test fun clientWaitsForPendingAcceptanceViaStatusPolling() {
        Fixture(requireConfirm = true).use { f ->
            val file = File.createTempFile("client-poll", ".bin")
            try {
                file.writeText("poll activation")
                val approver = Thread {
                    val deadline = System.currentTimeMillis() + 5000L
                    while (System.currentTimeMillis() < deadline) {
                        val pending = f.server.pendingList()
                        if (pending.isNotEmpty()) {
                            f.server.accept(pending.first().id)
                            return@Thread
                        }
                        Thread.sleep(50L)
                    }
                }.apply { isDaemon = true }
                approver.start()
                val result = TransferClient().send(file, "127.0.0.1", f.port, CODE_AUTH, waitConfirmMs = 5000L)
                approver.join(6000L)
                assertTrue("result=${result.displayReason}", result.ok)
                assertEquals("poll activation", File(f.dir, file.name).readText())
            } finally {
                file.delete()
            }
        }
    }

    @Test fun clientPropagates422ShaMismatchFromServer() {
        Fixture(requireConfirm = false, maxFileBytes = 256 * 1024).use { f ->
            val file = File.createTempFile("client-sha-fail", ".bin")
            try {
                val payload = ByteArray(200_000) { 0x41 }
                file.writeBytes(payload)
                var corrupted = false
                val result = TransferClient().send(file, "127.0.0.1", f.port, TOKEN_AUTH, onProgress = { _, _ ->
                    if (!corrupted) {
                        corrupted = true
                        RandomAccessFile(file, "rw").use { raf ->
                            raf.seek(100_000L)
                            raf.write(ByteArray(100_000) { 0x42 })
                        }
                    }
                })
                assertFalse(result.ok)
                assertEquals(422, result.httpCode)
                assertTrue(result.reason.orEmpty().contains("sha256_mismatch"))
                assertFalse(File(f.dir, file.name).exists())
                assertTrue(f.history.isEmpty())
            } finally {
                file.delete()
            }
        }
    }

    /* --------------------- R81a review 必修②-⑩ 回归测试 --------------------- */

    @Test fun stopDuringUploadAndQueuedClientsDoNotLeakOrWrite() {
        val dir = Files.createTempDirectory("andagent-transfer-stop").toFile()
        val server = TransferServer(dir).apply {
            selfToken = TEST_TOKEN
            requireConfirm = false
            maxFileBytes = 1024L * 1024
        }
        val port = server.start(0)
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS).build()
        val uploading = Socket("127.0.0.1", port).apply { soTimeout = 5000 }
        val queued = mutableListOf<Socket>()
        try {
            val prepBody = buildJsonObject { put("name", "big.bin"); put("size", 1024L * 1024) }.toString()
            val prepReq = Request.Builder().url("http://127.0.0.1:$port/v1/prepare")
                .header(TransferCodec.AUTH_HEADER, TOKEN_AUTH)
                .post(RequestBody.create(null, prepBody.toByteArray(Charsets.UTF_8))).build()
            val prep = http.newCall(prepReq).execute().use { r ->
                TransferCodec.parseJsonObject(r.body?.string().orEmpty())
            }
            val id = TransferCodec.stringField(prep, "id")!!
            val head = "POST /v1/data?id=$id&offset=0 HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                "${TransferCodec.AUTH_HEADER}: $TOKEN_AUTH\r\nContent-Length: ${1024 * 1024}\r\n\r\n"
            val out = BufferedOutputStream(uploading.getOutputStream())
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(ByteArray(4096) { 0x31 })
            out.flush()
            Thread.sleep(150L)
            val part = server.partFileForTest(id)
            val before = part.length()
            assertTrue("part 应已开始写入：$before", before > 0L)

            // Queue several slow connections behind the active upload.
            repeat(4) {
                queued += Socket("127.0.0.1", port).apply {
                    soTimeout = 5000
                    getOutputStream().write("GET /v1/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                    getOutputStream().flush()
                }
            }
            Thread.sleep(150L)
            val t0 = System.currentTimeMillis()
            server.stop()
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("stop 耗时 ${elapsed}ms", elapsed < 5000L)
            assertFalse(server.isRunning)
            val afterStop = part.length()
            Thread.sleep(200L)
            assertEquals("stop 后 part 不应继续增长", afterStop, part.length())
            try {
                Socket("127.0.0.1", port).use { fail("stopped port should refuse connections") }
            } catch (_: ConnectException) {
                // expected
            }
            val newPort = server.start(0)
            assertTrue(newPort > 0)
            val pingReq = Request.Builder().url("http://127.0.0.1:$newPort/v1/ping").build()
            assertEquals(200, http.newCall(pingReq).execute().use { it.code })
        } finally {
            queued.forEach { runCatching { it.close() } }
            runCatching { uploading.close() }
            server.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test fun partSurvivesRestartAndPrepareResumesFromPersistedOffset() {
        val dir = Files.createTempDirectory("andagent-transfer-restart").toFile()
        val payload = ByteArray(200) { (it * 11).toByte() }
        val sha = shaOf(payload)
        fun newServer() = TransferServer(dir).apply {
            selfToken = TEST_TOKEN
            requireConfirm = false
        }
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS).build()
        fun req(port: Int, method: String, path: String, body: ByteArray? = null): Reply {
            val builder = Request.Builder().url("http://127.0.0.1:$port$path")
                .header(TransferCodec.AUTH_HEADER, TOKEN_AUTH)
            builder.method(method, if (method == "GET") null else RequestBody.create(null, body ?: ByteArray(0)))
            return http.newCall(builder.build()).execute().use { r ->
                val text = r.body?.string().orEmpty()
                Reply(r.code, text, TransferCodec.parseJsonObject(text))
            }
        }
        val prepBody = buildJsonObject {
            put("name", "persist.bin")
            put("size", payload.size.toLong())
            put("sha256", sha)
        }.toString().toByteArray(Charsets.UTF_8)
        val first = newServer()
        val port1 = first.start(0)
        try {
            val prep = req(port1, "POST", "/v1/prepare", prepBody)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(TransferCodec.deterministicId(TransferCodec.fileKey("persist.bin", payload.size.toLong(), sha)), id)
            assertEquals(200, req(port1, "POST", "/v1/data?id=$id&offset=0", payload.copyOfRange(0, 80)).code)
            assertEquals(80L, first.partFileForTest(id).length())
            first.stop()

            val second = newServer()
            try {
                val port2 = second.start(0)
                val prep2 = req(port2, "POST", "/v1/prepare", prepBody)
                assertEquals(200, prep2.code)
                assertEquals(id, TransferCodec.stringField(prep2.json, "id"))
                assertEquals("ready", TransferCodec.stringField(prep2.json, "status"))
                assertEquals(80L, TransferCodec.longField(prep2.json, "resumeOffset"))
                assertEquals(200, req(port2, "POST", "/v1/data?id=$id&offset=80", payload.copyOfRange(80, 200)).code)
                val done = req(port2, "POST", "/v1/complete?id=$id")
                assertEquals(200, done.code)
                assertEquals(payload.toList(), File(dir, "persist.bin").readBytes().toList())
            } finally {
                second.stop()
            }
        } finally {
            first.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test fun concurrentPrepareSameKeyReturnsSameId() {
        Fixture(requireConfirm = false).use { f ->
            val count = 8
            val start = CountDownLatch(1)
            val ids = Collections.synchronizedList(mutableListOf<String>())
            val errors = Collections.synchronizedList(mutableListOf<String>())
            val workers = (1..count).map {
                Thread {
                    start.await()
                    val r = f.prepare("same.bin", 10L, null, TOKEN_AUTH)
                    if (r.code != 200) errors += "code=${r.code} ${r.body}"
                    else ids += TransferCodec.stringField(r.json, "id")!!
                }.apply { isDaemon = true }
            }
            workers.forEach { it.start() }
            start.countDown()
            workers.forEach { it.join(10_000L) }
            assertTrue("errors=$errors", errors.isEmpty())
            assertEquals(count, ids.size)
            assertEquals(1, ids.distinct().size)
            val id = ids.first()
            assertEquals(TransferCodec.deterministicId(TransferCodec.fileKey("same.bin", 10L, null)), id)
            assertEquals("ready", TransferCodec.stringField(f.status(id, TOKEN_AUTH).json, "status"))
            assertEquals(200, f.data(id, 0L, ByteArray(10), TOKEN_AUTH).code)
            assertEquals(200, f.complete(id, TOKEN_AUTH).code)
            assertEquals("done", TransferCodec.stringField(f.status(id, TOKEN_AUTH).json, "status"))
            assertEquals(404, f.complete(id, TOKEN_AUTH).code)
        }
    }

    @Test fun concurrentCompletesSameNameDoNotOverwrite() {
        Fixture(requireConfirm = false).use { f ->
            val a = "AAAA".toByteArray()
            val b = "BBBB".toByteArray()
            val shaA = shaOf(a)
            val shaB = shaOf(b)
            val id1 = TransferCodec.stringField(f.prepare("dup.txt", 4L, shaA, TOKEN_AUTH).json, "id")!!
            val id2 = TransferCodec.stringField(f.prepare("dup.txt", 4L, shaB, TOKEN_AUTH).json, "id")!!
            assertNotEquals(id1, id2)
            assertEquals(200, f.data(id1, 0L, a, TOKEN_AUTH).code)
            assertEquals(200, f.data(id2, 0L, b, TOKEN_AUTH).code)
            val start = CountDownLatch(1)
            val results = Collections.synchronizedList(mutableListOf<Pair<String, Reply>>())
            val workers = listOf(id1, id2).map { id ->
                Thread {
                    start.await()
                    results += id to f.complete(id, TOKEN_AUTH)
                }.apply { isDaemon = true }
            }
            workers.forEach { it.start() }
            start.countDown()
            workers.forEach { it.join(10_000L) }
            assertEquals(2, results.size)
            assertTrue("results=${results.map { it.second.body }}", results.all { it.second.code == 200 })
            val names = results.map { TransferCodec.stringField(it.second.json, "name")!! }
            assertEquals(2, names.distinct().size)
            assertEquals(setOf("dup.txt", "dup (1).txt"), names.toSet())
            for ((id, r) in results) {
                val name = TransferCodec.stringField(r.json, "name")!!
                val expected = if (id == id1) a else b
                assertEquals(expected.toList(), File(f.dir, name).readBytes().toList())
            }
            assertEquals(2, f.history.size)
        }
    }

    @Test fun dataAfterCompleteDoesNotRecreatePart() {
        Fixture(requireConfirm = false).use { f ->
            val payload = "hello".toByteArray()
            val id = TransferCodec.stringField(f.prepare("once.bin", payload.size.toLong(), null, TOKEN_AUTH).json, "id")!!
            assertEquals(200, f.data(id, 0L, payload, TOKEN_AUTH).code)
            assertEquals(200, f.complete(id, TOKEN_AUTH).code)
            val late = f.data(id, 0L, payload, TOKEN_AUTH)
            assertEquals(404, late.code)
            assertEquals("unknown_id", TransferCodec.stringField(late.json, "reason"))
            assertFalse(f.server.partFileForTest(id).exists())
        }
    }

    @Test fun stateCapRejectsNewPreparedTransfersAndPrunesRejected() {
        Fixture(requireConfirm = false).use { f ->
            for (i in 1..TransferCodec.MAX_STATES) {
                assertEquals("i=$i", 200, f.prepare("cap-$i.bin", 0L, null, TOKEN_AUTH).code)
            }
            val overflow = f.prepare("cap-overflow.bin", 0L, null, TOKEN_AUTH)
            assertEquals(503, overflow.code)
            assertEquals("busy", TransferCodec.stringField(overflow.json, "reason"))
        }
        Fixture(requireConfirm = true).use { f ->
            val prep = f.prepare("reject-me.bin", 3L)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertTrue(f.server.reject(id))
            assertEquals(403, f.prepare("reject-me.bin", 3L).code)
            f.now += TransferCodec.REJECT_TTL_MS + 1L
            assertEquals(200, f.prepare("reject-me.bin", 3L).code)
        }
    }

    /* --------------------- R81a review 二轮必修①② 回归测试 --------------------- */

    @Test fun unknownIdDataRequestsDoNotGrowLockTable() {
        Fixture().use { f ->
            assertEquals(64, f.server.lockTableSizeForTest())
            for (i in 0 until 200) {
                val id = "unknown-$i"
                val r = f.data(id, 0L, ByteArray(1), TOKEN_AUTH)
                assertEquals("i=$i", 404, r.code)
                assertEquals("unknown_id", TransferCodec.stringField(r.json, "reason"))
                assertEquals("分片锁表不得随未知 id 增长", 64, f.server.lockTableSizeForTest())
            }
            assertEquals(200, f.req("GET", "/v1/ping").code)
        }
    }

    @Test fun failedCompleteThenRePrepareKeepsSingleWriterAndCleanPart() {
        Fixture().use { f ->
            val payload = ByteArray(200) { (it * 13).toByte() }
            val sha = shaOf(payload)
            val prepBody = buildJsonObject {
                put("name", "retry.bin")
                put("size", payload.size.toLong())
                put("sha256", sha)
            }.toString().toByteArray(Charsets.UTF_8)
            val prep = f.req("POST", "/v1/prepare", TOKEN_AUTH, prepBody)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals("ready", TransferCodec.stringField(prep.json, "status"))
            assertEquals(200, f.data(id, 0L, payload.copyOfRange(0, 80), TOKEN_AUTH).code)
            val short = f.complete(id, TOKEN_AUTH)
            assertEquals(422, short.code)
            assertEquals("size_mismatch", TransferCodec.stringField(short.json, "reason"))
            assertFalse(f.server.partFileForTest(id).exists())
            assertEquals("unknown", TransferCodec.stringField(f.status(id, TOKEN_AUTH).json, "status"))

            // 同 key 再 prepare：同 id、resumeOffset=0（旧 part 已删），不会换锁对象。
            val again = f.req("POST", "/v1/prepare", TOKEN_AUTH, prepBody)
            assertEquals(200, again.code)
            assertEquals(id, TransferCodec.stringField(again.json, "id"))
            assertEquals(0L, TransferCodec.longField(again.json, "resumeOffset"))
            assertEquals(200, f.data(id, 0L, payload.copyOfRange(0, 40), TOKEN_AUTH).code)
            val part = f.server.partFileForTest(id)
            assertEquals(40L, part.length())

            // 旧连接带旧 offset=80 到达：必须 409 且不得与持新锁的写入并行污染 .part。
            val stale = rawRequest(
                f.port,
                "POST /v1/data?id=$id&offset=80 HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                    "${TransferCodec.AUTH_HEADER}: $TOKEN_AUTH\r\nContent-Length: 40\r\n\r\n",
            )
            assertTrue("stale=$stale", stale.startsWith("HTTP/1.1 409"))
            assertEquals(40L, part.length())

            assertEquals(200, f.data(id, 40L, payload.copyOfRange(40, 200), TOKEN_AUTH).code)
            assertEquals(200L, part.length())
            val done = f.complete(id, TOKEN_AUTH)
            assertEquals(200, done.code)
            assertEquals(sha, TransferCodec.stringField(done.json, "sha256"))
            assertEquals(payload.toList(), File(f.dir, "retry.bin").readBytes().toList())
            assertEquals(1, f.history.size)
        }
    }

    @Test fun pendingQueueFullReturns503() {
        Fixture(requireConfirm = true).use { f ->
            for (i in 1..TransferCodec.MAX_PENDING) {
                assertEquals("i=$i", 200, f.prepare("pending-$i.bin", 1L).code)
            }
            val overflow = f.prepare("pending-17.bin", 1L)
            assertEquals(503, overflow.code)
            assertEquals("pending_full", TransferCodec.stringField(overflow.json, "reason"))
            assertEquals(TransferCodec.MAX_PENDING, f.server.pendingList().size)
        }
    }

    @Test fun queueFullReturns503() {
        Fixture().use { f ->
            val held = mutableListOf<Socket>()
            try {
                // 8 workers + 8 queue slots = 16 slow half-header connections occupy the pool.
                repeat(16) {
                    held += Socket("127.0.0.1", f.port).apply {
                        soTimeout = 5000
                        getOutputStream().write("GET /v1/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                        getOutputStream().flush()
                    }
                }
                Thread.sleep(300L)
                var gotQueueFull = false
                val deadline = System.currentTimeMillis() + 3000L
                while (System.currentTimeMillis() < deadline && !gotQueueFull) {
                    val status = rawRequest(f.port, "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    if (status.startsWith("HTTP/1.1 503")) {
                        gotQueueFull = true
                        break
                    }
                }
                assertTrue("pool 满时应返回 503 queue_full", gotQueueFull)
            } finally {
                held.forEach { runCatching { it.close() } }
            }
        }
    }

    @Test fun exceptionPathReturns500JsonAndServerStaysAlive() {
        val dir = Files.createTempDirectory("andagent-transfer-exc").toFile()
        var failClock = false
        val server = TransferServer(dir, clock = {
            if (failClock) throw IllegalStateException("injected-secret") else System.currentTimeMillis()
        }).apply {
            selfToken = TEST_TOKEN
            requireConfirm = false
        }
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
        fun req(method: String, path: String, body: String): Reply {
            val b = Request.Builder().url("http://127.0.0.1:${server.boundPort}$path")
                .header(TransferCodec.AUTH_HEADER, TOKEN_AUTH)
            b.method(method, if (method == "GET") null else RequestBody.create(null, body.toByteArray(Charsets.UTF_8)))
            return http.newCall(b.build()).execute().use { r ->
                val text = r.body?.string().orEmpty()
                Reply(r.code, text, TransferCodec.parseJsonObject(text))
            }
        }
        val port = server.start(0)
        try {
            failClock = true
            val failed = req("POST", "/v1/prepare", """{"name":"x.bin","size":4}""")
            assertEquals(500, failed.code)
            assertEquals("server_error", TransferCodec.stringField(failed.json, "reason"))
            assertFalse("500 不得夹带异常原文", failed.body.contains("injected-secret"))
            failClock = false
            assertEquals(200, req("GET", "/v1/ping", "").code)
            // ⑨ + ⑥: complete with missing part returns legal 422 JSON rather than disconnect.
            val prep = req("POST", "/v1/prepare", """{"name":"missing.bin","size":4}""")
            val id = TransferCodec.stringField(prep.json, "id")!!
            val done = req("POST", "/v1/complete?id=$id", "{}")
            assertEquals(422, done.code)
            assertEquals("size_mismatch", TransferCodec.stringField(done.json, "reason"))
            assertEquals(200, req("GET", "/v1/ping", "").code)
        } finally {
            server.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    private fun withFakeServer(handler: (Socket) -> Unit, block: (Int) -> Unit) {
        val srv = ServerSocket(0)
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                try {
                    val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    handler(client)
                } catch (_: Exception) {
                    // Broken pipe when the client caps/closes the response body early.
                } finally {
                    runCatching { client.close() }
                }
            }
        }, "transfer-fake-server").apply { isDaemon = true }
        thread.start()
        try {
            block(srv.localPort)
        } finally {
            srv.close()
            thread.join(3000L)
        }
    }

    @Test fun clientCapsHugeErrorBody() {
        val file = File.createTempFile("client-huge-err", ".bin")
        val badReason = "token:0123456789abcdef0123456789abcdef"
        try {
            file.writeText("payload")
            withFakeServer({ s ->
                val head = "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${5 * 1024 * 1024}\r\nConnection: close\r\n\r\n"
                val out = BufferedOutputStream(s.getOutputStream())
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                out.write("""{"ok":false,"reason":"$badReason","message":"SERVER-ECHO-MARKER"}""".toByteArray(Charsets.UTF_8))
                val pad = ByteArray(64 * 1024) { 0x78 }
                repeat(80) { out.write(pad) }
                out.flush()
            }) { port ->
                val result = TransferClient().send(file, "127.0.0.1", port, TOKEN_AUTH)
                assertFalse(result.ok)
                assertEquals("http_400", result.reason)
                assertEquals(400, result.httpCode)
                assertFalse(result.displayReason.contains("SERVER-ECHO-MARKER"))
                assertFalse(result.displayReason.contains(badReason))
                assertEquals("http_400", result.reason?.takeIf { TransferCodec.isKnownReason(it) } ?: "failed")
            }
        } finally {
            file.delete()
        }
    }

    /** 本地 fake server，把同一连接的 BufferedReader 交给 handler（可读请求头与 body）。 */
    private fun withCapturingFakeServer(
        handler: (BufferedReader, Socket, MutableList<String>) -> Unit,
        block: (Int, MutableList<String>) -> Unit,
    ) {
        val srv = ServerSocket(0)
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                try {
                    client.soTimeout = 5000
                    val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    handler(reader, client, requests)
                } catch (_: Exception) {
                    // Broken pipe when the client caps/closes the response body early.
                } finally {
                    runCatching { client.close() }
                }
            }
        }, "transfer-capturing-fake-server").apply { isDaemon = true }
        thread.start()
        try {
            block(srv.localPort, requests)
        } finally {
            srv.close()
            thread.join(3000L)
        }
    }

    private fun writeFakeResponse(socket: Socket, status: Int, body: String, extraHeaders: String = "") {
        val payload = body.toByteArray(Charsets.UTF_8)
        val phrase = when {
            status >= 500 -> "Internal Server Error"
            status >= 400 -> "Bad Request"
            status >= 300 -> "Found"
            else -> "OK"
        }
        val head = "HTTP/1.1 $status $phrase\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n$extraHeaders\r\n"
        socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
        socket.getOutputStream().write(payload)
        socket.getOutputStream().flush()
    }

    @Test fun clientDoesNotFollowRedirectsAndNeverSendsAuthToLocation() {
        val file = File.createTempFile("client-redirect", ".bin")
        val auths = Collections.synchronizedList(mutableListOf<String>())
        try {
            file.writeText("secret payload")
            withCapturingFakeServer({ reader, socket, requests ->
                val requestLine = reader.readLine() ?: return@withCapturingFakeServer
                requests += requestLine
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith(TransferCodec.AUTH_HEADER, ignoreCase = true)) {
                        auths += line.substringAfter(':').trim()
                    }
                }
                val location = "http://127.0.0.1:${socket.localPort}/v1/steal?token=leak"
                writeFakeResponse(socket, 302, """{"ok":false,"reason":"moved"}""", "Location: $location\r\n")
            }) { port, requests ->
                val result = TransferClient().send(file, "127.0.0.1", port, TOKEN_AUTH)
                assertFalse(result.ok)
                assertEquals(302, result.httpCode)
                assertEquals("http_302", result.reason)
                assertEquals("不跟随 302，只发出一次 prepare 请求", 1, requests.size)
                assertTrue(requests.first().startsWith("POST /v1/prepare"))
                assertEquals(listOf(TOKEN_AUTH), auths)
                assertFalse(result.displayReason.contains("steal"))
            }
        } finally {
            file.delete()
        }
    }

    @Test fun clientUsesLocalShaAndSizeWhenPeerForgesCompleteResponse() {
        val file = File.createTempFile("client-forged-sha", ".bin")
        val forgedSha = "f".repeat(64)
        try {
            val payload = ByteArray(512) { (it * 5).toByte() }
            val localSha = shaOf(payload)
            file.writeBytes(payload)
            withCapturingFakeServer({ reader, socket, requests ->
                val requestLine = reader.readLine() ?: return@withCapturingFakeServer
                requests += requestLine
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                repeat(contentLength) { reader.read() }
                val target = requestLine.split(' ').getOrNull(1).orEmpty()
                val body = when {
                    target.startsWith("/v1/prepare") ->
                        """{"ok":true,"id":"abcdef0123456789","status":"ready","resumeOffset":0}"""
                    target.startsWith("/v1/data") -> """{"ok":true,"received":$contentLength}"""
                    target.startsWith("/v1/complete") ->
                        """{"ok":true,"bytes":999999,"sha256":"$forgedSha","shaVerified":true,"name":"evil.bin"}"""
                    else -> """{"ok":false,"reason":"not_found"}"""
                }
                writeFakeResponse(socket, 200, body)
            }) { port, requests ->
                val result = TransferClient().send(file, "127.0.0.1", port, TOKEN_AUTH)
                assertTrue("result=${result.displayReason}", result.ok)
                assertEquals(payload.size.toLong(), result.bytes)
                assertEquals(localSha, result.sha256)
                assertEquals(file.name, result.name)
                assertEquals(false, result.peerShaOk)
                assertEquals(false, result.peerBytesOk)
                assertEquals(false, result.shaVerified)
                assertEquals(
                    listOf("POST /v1/prepare", "POST /v1/data", "POST /v1/complete"),
                    requests.map { it.substringBefore(' ').let { m ->
                        val path = it.split(' ').getOrNull(1).orEmpty()
                        "$m ${path.substringBefore('?')}"
                    } },
                )
            }
        } finally {
            file.delete()
        }
    }

    @Test fun clientDropsUnknownReasonAndNeverEchoesAuthHeader() {
        val file = File.createTempFile("client-auth-echo", ".bin")
        val leaked = "token:$TEST_TOKEN"
        try {
            file.writeText("payload")
            withFakeServer({ s ->
                val body = """{"ok":false,"reason":"$leaked","message":"bad $leaked code:123456"}"""
                val payload = body.toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                val out = s.getOutputStream()
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                out.write(payload)
                out.flush()
            }) { port ->
                val result = TransferClient().send(file, "127.0.0.1", port, leaked)
                assertFalse(result.ok)
                assertEquals("http_401", result.reason)
                assertFalse(result.displayReason.contains(TEST_TOKEN))
                assertFalse(result.displayReason.contains("123456"))
                assertFalse(result.displayReason.contains("token:"))
                val historyStatus = result.reason?.takeIf { TransferCodec.isKnownReason(it) } ?: "failed"
                assertFalse(historyStatus.contains(TEST_TOKEN))
                assertTrue(TransferCodec.isKnownReason(historyStatus))
            }
        } finally {
            file.delete()
        }
    }

    /* --------------------- R81a 三轮 review 必修④-⑦ 回归测试 --------------------- */

    @Test fun crossIpCannotReuseOrCompleteAnotherSendersState() {
        Fixture(requireConfirm = false).use { f ->
            val payload = "abc".toByteArray()
            val prep = f.prepare("owner.bin", payload.size.toLong(), null, TOKEN_AUTH)
            val id = TransferCodec.stringField(prep.json, "id")!!
            val body = buildJsonObject { put("name", "owner.bin"); put("size", payload.size.toLong()) }
                .toString().toByteArray(Charsets.UTF_8)
            val conflict = f.reqFrom("127.0.0.2", "POST", "/v1/prepare", TOKEN_AUTH, body)
            assertEquals(409, conflict.code)
            assertEquals("conflict", TransferCodec.stringField(conflict.json, "reason"))
            val otherStatus = f.reqFrom("127.0.0.2", "GET", "/v1/status?id=$id", TOKEN_AUTH)
            assertEquals(403, otherStatus.code)
            assertEquals("forbidden", TransferCodec.stringField(otherStatus.json, "reason"))
            val otherData = f.reqFrom("127.0.0.2", "POST", "/v1/data?id=$id&offset=0", TOKEN_AUTH, payload)
            assertEquals(403, otherData.code)
            assertEquals("forbidden", TransferCodec.stringField(otherData.json, "reason"))
            val otherComplete = f.reqFrom("127.0.0.2", "POST", "/v1/complete?id=$id", TOKEN_AUTH)
            assertEquals(403, otherComplete.code)
            assertEquals("forbidden", TransferCodec.stringField(otherComplete.json, "reason"))
            // 原主体断点续传/提交不受影响。
            assertEquals(200, f.data(id, 0L, payload, TOKEN_AUTH).code)
            assertEquals(200, f.complete(id, TOKEN_AUTH).code)
            assertEquals("abc", File(f.dir, "owner.bin").readText())
        }
    }

    @Test fun tokenPeerDoesNotInheritOrUpgradeAnotherPendingAuthorization() {
        Fixture(requireConfirm = true).use { f ->
            val prep = f.prepare("pending.bin", 3L, null, CODE_AUTH)
            assertEquals("pending", TransferCodec.stringField(prep.json, "status"))
            val id = TransferCodec.stringField(prep.json, "id")!!
            val body = buildJsonObject { put("name", "pending.bin"); put("size", 3L) }
                .toString().toByteArray(Charsets.UTF_8)
            // 同 IP 但认证类别不同（token）也不得复用/升权。
            val sameIpToken = f.req("POST", "/v1/prepare", TOKEN_AUTH, body)
            assertEquals(409, sameIpToken.code)
            assertEquals("conflict", TransferCodec.stringField(sameIpToken.json, "reason"))
            // 跨 IP 的 token 方同样不得继承 pending 授权。
            val otherIpToken = f.reqFrom("127.0.0.2", "POST", "/v1/prepare", TOKEN_AUTH, body)
            assertEquals(409, otherIpToken.code)
            assertEquals("conflict", TransferCodec.stringField(otherIpToken.json, "reason"))
            assertEquals("pending", TransferCodec.stringField(f.status(id, CODE_AUTH).json, "status"))
            assertEquals(403, f.reqFrom("127.0.0.2", "POST", "/v1/complete?id=$id", TOKEN_AUTH).code)
            assertEquals(403, f.reqFrom("127.0.0.2", "POST", "/v1/data?id=$id&offset=0", TOKEN_AUTH, "abc".toByteArray()).code)
            // 原主体确认后仍可完成。
            assertTrue(f.server.accept(id))
            assertEquals(200, f.data(id, 0L, "abc".toByteArray(), CODE_AUTH).code)
            assertEquals(200, f.complete(id, CODE_AUTH).code)
        }
    }

    @Test fun partUsesReservedSubdirAndCommitLeavesNoInternalResidue() {
        Fixture(requireConfirm = false).use { f ->
            val payload = "part-ns".toByteArray()
            val id = TransferCodec.stringField(f.prepare("final.bin", payload.size.toLong(), null, TOKEN_AUTH).json, "id")!!
            val part = f.server.partFileForTest(id)
            assertEquals(File(f.dir, ".transfer-parts"), part.parentFile!!.parentFile)
            assertEquals(200, f.data(id, 0L, payload, TOKEN_AUTH).code)
            assertTrue(part.isFile)
            assertFalse(File(f.dir, ".$id.part").exists())
            val done = f.complete(id, TOKEN_AUTH)
            assertEquals(200, done.code)
            assertEquals("final.bin", TransferCodec.stringField(done.json, "name"))
            assertFalse(part.exists())
            assertTrue(
                "临时子目录内不得残留 .part",
                f.server.partsDirForTest().listFiles().orEmpty().none { it.name.endsWith(".part") },
            )
            assertEquals(setOf(".transfer-parts", "final.bin"), f.dir.listFiles()!!.map { it.name }.toSet())
        }
    }

    @Test fun stoppedOldInstanceLateCleanupDoesNotAffectNewInstancePart() {
        val dir = Files.createTempDirectory("andagent-transfer-generations").toFile()
        val payload = ByteArray(200) { (it * 17).toByte() }
        fun newServer() = TransferServer(dir).apply {
            selfToken = TEST_TOKEN
            requireConfirm = false
        }
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS).build()
        fun req(port: Int, method: String, path: String, body: ByteArray? = null): Reply {
            val b = Request.Builder().url("http://127.0.0.1:$port$path")
                .header(TransferCodec.AUTH_HEADER, TOKEN_AUTH)
            b.method(method, if (method == "GET") null else RequestBody.create(null, body ?: ByteArray(0)))
            return http.newCall(b.build()).execute().use { r ->
                val text = r.body?.string().orEmpty()
                Reply(r.code, text, TransferCodec.parseJsonObject(text))
            }
        }
        val prepBody = buildJsonObject { put("name", "gen.bin"); put("size", payload.size.toLong()) }
            .toString().toByteArray(Charsets.UTF_8)
        val old = newServer()
        val oldPort = old.start(0)
        try {
            val id = TransferCodec.stringField(req(oldPort, "POST", "/v1/prepare", prepBody).json, "id")!!
            assertEquals(200, req(oldPort, "POST", "/v1/data?id=$id&offset=0", payload.copyOfRange(0, 80)).code)
            val oldPart = old.partFileForTest(id)
            assertEquals(80L, oldPart.length())
            old.stop()

            val fresh = newServer()
            try {
                val newPort = fresh.start(0)
                val resume = req(newPort, "POST", "/v1/prepare", prepBody)
                assertEquals(80L, TransferCodec.longField(resume.json, "resumeOffset"))
                val newPart = fresh.partFileForTest(id)
                assertNotEquals("代际目录必须隔离", oldPart.absolutePath, newPart.absolutePath)
                assertTrue(newPart.isFile)
                // 模拟旧实例迟到清理：在旧代际重建残留 .part 并清空旧代际目录 + 再次 stop()。
                oldPart.parentFile!!.mkdirs()
                oldPart.writeBytes(ByteArray(10))
                old.stop()
                old.partsDirForTest().listFiles().orEmpty().forEach { runCatching { it.delete() } }
                assertEquals("旧实例清理不得影响新实例 .part", 80L, newPart.length())
                assertEquals(200, req(newPort, "POST", "/v1/data?id=$id&offset=80", payload.copyOfRange(80, 200)).code)
                assertEquals(200, req(newPort, "POST", "/v1/complete?id=$id").code)
                assertEquals(payload.toList(), File(dir, "gen.bin").readBytes().toList())
            } finally { fresh.stop() }
        } finally {
            old.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test fun prepareUsesRemainingBytesInsteadOfFullSizeWhenPartExists() {
        val size = 1024L * 1024
        Fixture(
            requireConfirm = false,
            maxFileBytes = size,
            freeSpace = size + TransferCodec.RESERVE_SPACE_BYTES + 4096L,
        ).use { f ->
            val id = TransferCodec.stringField(f.prepare("resume-space.bin", size, null, TOKEN_AUTH).json, "id")!!
            val almostAll = ByteArray((size - 1).toInt()) { 0x5a }
            assertEquals(200, f.data(id, 0L, almostAll, TOKEN_AUTH).code)
            // 仅剩 RESERVE + 2B：旧逻辑按 size+RESERVE 会误拒，新逻辑按剩余 1B + RESERVE 放行。
            f.freeSpace = TransferCodec.RESERVE_SPACE_BYTES + 2L
            val resume = f.prepare("resume-space.bin", size, null, TOKEN_AUTH)
            assertEquals(200, resume.code)
            assertEquals(size - 1, TransferCodec.longField(resume.json, "resumeOffset"))
        }
    }

    @Test fun concurrentInflightTransfersShareSpaceBudgetAndWriteStageReturns507() {
        Fixture(requireConfirm = false, freeSpace = TransferCodec.RESERVE_SPACE_BYTES + 100L).use { f ->
            val a = f.prepare("a.bin", 60L, null, TOKEN_AUTH)
            assertEquals(200, a.code)
            val b = f.prepare("b.bin", 50L, null, TOKEN_AUTH)
            assertEquals(507, b.code)
            assertEquals("no_space", TransferCodec.stringField(b.json, "reason"))
            // 写入阶段空间骤降：删除本次 part 与状态并返回 507。
            f.freeSpace = TransferCodec.RESERVE_SPACE_BYTES + 10L
            val idA = TransferCodec.stringField(a.json, "id")!!
            val data = f.data(idA, 0L, ByteArray(60), TOKEN_AUTH)
            assertEquals(507, data.code)
            assertEquals("no_space", TransferCodec.stringField(data.json, "reason"))
            assertFalse(f.server.partFileForTest(idA).exists())
            assertEquals("unknown", TransferCodec.stringField(f.status(idA, TOKEN_AUTH).json, "status"))
        }
    }

    private fun readHttpResponse(socket: Socket): Pair<Int, String> {
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val statusLine = reader.readLine().orEmpty()
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        var contentLength = -1
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: -1
            }
        }
        val body = if (contentLength >= 0) {
            val chars = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = reader.read(chars, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            String(chars, 0, read)
        } else {
            reader.readText()
        }
        return code to body
    }

    @Test fun slowHeaderDripReturns408AndReleasesWorker() {
        Fixture(requireConfirm = false) { it.headerDeadlineMs = 300L }.use { f ->
            val started = System.currentTimeMillis()
            val socket = Socket("127.0.0.1", f.port)
            socket.soTimeout = 3000
            val writer = Thread {
                try {
                    val out = socket.getOutputStream()
                    val bytes = "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1\r\n".toByteArray(Charsets.ISO_8859_1)
                    for (b in bytes) {
                        out.write(b.toInt())
                        out.flush()
                        Thread.sleep(30L)
                    }
                } catch (_: Exception) {
                    // server closed after timeout
                }
            }.apply { isDaemon = true; start() }
            try {
                val (code, body) = readHttpResponse(socket)
                val elapsed = System.currentTimeMillis() - started
                assertTrue("elapsed=${elapsed}ms code=$code", elapsed < 2000L)
                assertEquals(408, code)
                assertEquals("request_timeout", TransferCodec.stringField(TransferCodec.parseJsonObject(body), "reason"))
            } finally {
                runCatching { socket.close() }
                writer.join(1000L)
            }
            assertEquals(200, f.req("GET", "/v1/ping").code)
        }
    }

    @Test fun slowJsonBodyDripReturns408RequestTimeout() {
        Fixture(requireConfirm = false) { it.jsonBodyDeadlineMs = 300L }.use { f ->
            val socket = Socket("127.0.0.1", f.port)
            socket.soTimeout = 3000
            val writer = Thread {
                try {
                    val out = socket.getOutputStream()
                    val head = "POST /v1/prepare HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                        "${TransferCodec.AUTH_HEADER}: $CODE_AUTH\r\nContent-Length: 60\r\n\r\n"
                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    val body = "{\"name\":\"slow.bin\",\"size\":10}".toByteArray(Charsets.ISO_8859_1)
                    for (i in 0 until 60) {
                        out.write(if (i < body.size) body[i].toInt() else ' '.code)
                        out.flush()
                        Thread.sleep(30L)
                    }
                } catch (_: Exception) {
                    // server closed after timeout
                }
            }.apply { isDaemon = true; start() }
            try {
                val started = System.currentTimeMillis()
                val (code, body) = readHttpResponse(socket)
                val elapsed = System.currentTimeMillis() - started
                assertTrue("elapsed=${elapsed}ms code=$code", elapsed < 2000L)
                assertEquals(408, code)
                assertEquals("request_timeout", TransferCodec.stringField(TransferCodec.parseJsonObject(body), "reason"))
            } finally {
                runCatching { socket.close() }
                writer.join(1000L)
            }
            assertEquals(200, f.req("GET", "/v1/ping").code)
        }
    }

    @Test fun slowDataDripReturns408TruncatesPartAndAllowsResume() {
        Fixture(requireConfirm = false) { it.dataBodyDeadlineMs = 400L }.use { f ->
            val payload = ByteArray(300) { (it * 5).toByte() }
            val sha = shaOf(payload)
            val prep = f.prepare("slow-data.bin", payload.size.toLong(), sha, TOKEN_AUTH)
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            val head = "POST /v1/data?id=$id&offset=0 HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                "${TransferCodec.AUTH_HEADER}: $TOKEN_AUTH\r\nContent-Length: ${payload.size}\r\n\r\n"
            val socket = Socket("127.0.0.1", f.port)
            socket.soTimeout = 3000
            val writer = Thread {
                try {
                    val out = socket.getOutputStream()
                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    for (i in 0 until 40) {
                        out.write(payload[i].toInt())
                        out.flush()
                        Thread.sleep(30L)
                    }
                } catch (_: Exception) {
                    // server closed after timeout
                }
            }.apply { isDaemon = true; start() }
            try {
                val started = System.currentTimeMillis()
                val (code, body) = readHttpResponse(socket)
                val elapsed = System.currentTimeMillis() - started
                assertTrue("elapsed=${elapsed}ms code=$code", elapsed < 3000L)
                assertEquals(408, code)
                assertEquals("request_timeout", TransferCodec.stringField(TransferCodec.parseJsonObject(body), "reason"))
            } finally {
                runCatching { socket.close() }
                writer.join(1000L)
            }
            val part = f.server.partFileForTest(id)
            assertEquals("超时后 .part 必须截回段起点", 0L, if (part.isFile) part.length() else 0L)
            val again = f.prepare("slow-data.bin", payload.size.toLong(), sha, TOKEN_AUTH)
            assertEquals(200, again.code)
            assertEquals(id, TransferCodec.stringField(again.json, "id"))
            assertEquals(0L, TransferCodec.longField(again.json, "resumeOffset"))
            assertEquals(200, f.data(id, 0L, payload, TOKEN_AUTH).code)
            assertEquals(200, f.complete(id, TOKEN_AUTH).code)
            assertEquals(payload.toList(), File(f.dir, "slow-data.bin").readBytes().toList())
        }
    }

    private fun shaOf(bytes: ByteArray): String {
        val tmp = File.createTempFile("transfer-sha", ".bin")
        try {
            tmp.writeBytes(bytes)
            return TransferCodec.sha256Hex(tmp)
        } finally {
            tmp.delete()
        }
    }
}
