package com.dc.andagent.tools

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** R81b-③: TransferTool 发送方向事件（progress + 唯一终态 done，含失败路径）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransferToolEventTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    private fun allowedDownloadFile(prefix: String): File {
        val dir = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        return File(dir, "$prefix-${System.nanoTime()}.bin")
    }

    @Test fun sendEmitsProgressAndExactlyOneDone() = runBlocking {
        val file = allowedDownloadFile("events-send")
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        val srv = ServerSocket(0)
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                try {
                    client.soTimeout = 5000
                    val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val line = reader.readLine() ?: continue
                    var contentLength = 0
                    while (true) {
                        val h = reader.readLine() ?: break
                        if (h.isEmpty()) break
                        if (h.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    repeat(contentLength) { reader.read() }
                    val target = line.split(' ').getOrNull(1).orEmpty()
                    val body = when {
                        target.startsWith("/v1/prepare") ->
                            """{"ok":true,"id":"abcdef0123456789","status":"ready","resumeOffset":0}"""
                        target.startsWith("/v1/data") -> """{"ok":true,"received":$contentLength}"""
                        target.startsWith("/v1/complete") ->
                            """{"ok":true,"bytes":$contentLength,"sha256":"${"0".repeat(64)}","shaVerified":true,"name":"x.bin"}"""
                        else -> """{"ok":false,"reason":"not_found"}"""
                    }
                    val payload = body.toByteArray(Charsets.UTF_8)
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
                    client.getOutputStream().write(payload)
                    client.getOutputStream().flush()
                } catch (_: Exception) {
                    // ignore disconnected client
                } finally {
                    runCatching { client.close() }
                }
            }
        }, "tool-events-peer").apply { isDaemon = true }
        thread.start()
        try {
            val payload = ByteArray(256) { (it * 3).toByte() }
            file.writeBytes(payload)
            val output = TransferTool(app, KvStore(app), "transfer_send", onEvent = { events.add(it) }).execute(
                buildJsonObject {
                    put("host", "127.0.0.1:${srv.localPort}")
                    put("paths", file.absolutePath)
                    put("code", "123456")
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            assertEquals(true, TransferCodec.boolField(root, "ok"))

            val progress = events.filter { it.type == "transfer.progress" }
            assertTrue("发送方向至少一条 progress", progress.isNotEmpty())
            val done = events.filter { it.type == "transfer.done" }
            assertEquals("恰好一条终态 done", 1, done.size)
            val de = done.first()
            val keyRegex = Regex("^send:[0-9a-f]{8}:0$")
            assertTrue("done key 必须匹配 send:<8hex>:0: ${de.key}", keyRegex.matches(de.key))
            assertTrue(progress.all { it.direction == "send" && it.key == de.key })
            assertEquals(true, de.ok)
            assertEquals(100, de.percent)
            assertEquals("send", de.direction)
            assertEquals(file.name, de.name)
            assertEquals(payload.size.toLong(), de.bytes)
            assertEquals(payload.size.toLong(), de.total)
        } finally {
            srv.close()
            thread.join(3000L)
            file.delete()
        }
    }

    @Test fun invalidPairingCodeEmitsDonePerPathWithKnownReason() = runBlocking {
        val f1 = allowedDownloadFile("badcode1").apply { writeBytes(byteArrayOf(1)) }
        val f2 = allowedDownloadFile("badcode2").apply { writeBytes(byteArrayOf(2)) }
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        try {
            val output = TransferTool(app, KvStore(app), "transfer_send", onEvent = { events.add(it) }).execute(
                buildJsonObject {
                    put("host", "127.0.0.1:8978")
                    put("paths", "${f1.absolutePath},${f2.absolutePath}")
                    put("code", "12345")
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            assertEquals(false, TransferCodec.boolField(root, "ok"))
            assertEquals("bad_pairing_code", TransferCodec.stringField(root, "reason"))
            assertPerPathDone(events, listOf(f1, f2), "bad_pairing_code")
        } finally {
            f1.delete()
            f2.delete()
        }
    }

    @Test fun unknownPeerEmitsDonePerPathWithKnownReason() = runBlocking {
        val f1 = allowedDownloadFile("badpeer1").apply { writeBytes(byteArrayOf(1)) }
        val f2 = allowedDownloadFile("badpeer2").apply { writeBytes(byteArrayOf(2)) }
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        try {
            val output = TransferTool(app, KvStore(app), "transfer_send", onEvent = { events.add(it) }).execute(
                buildJsonObject {
                    put("paths", "${f1.absolutePath},${f2.absolutePath}")
                    put("peer", "nope")
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            assertEquals(false, TransferCodec.boolField(root, "ok"))
            assertEquals("unknown_id", TransferCodec.stringField(root, "reason"))
            assertPerPathDone(events, listOf(f1, f2), "unknown_id")
        } finally {
            f1.delete()
            f2.delete()
        }
    }

    @Test fun invalidHostEmitsDonePerPathWithKnownReason() = runBlocking {
        val f1 = allowedDownloadFile("badhost1").apply { writeBytes(byteArrayOf(1)) }
        val f2 = allowedDownloadFile("badhost2").apply { writeBytes(byteArrayOf(2)) }
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        try {
            val output = TransferTool(app, KvStore(app), "transfer_send", onEvent = { events.add(it) }).execute(
                buildJsonObject {
                    put("host", "127.0.0.1:99999")
                    put("paths", "${f1.absolutePath},${f2.absolutePath}")
                    put("code", "123456")
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            assertEquals(false, TransferCodec.boolField(root, "ok"))
            assertEquals("bad_request", TransferCodec.stringField(root, "reason"))
            assertPerPathDone(events, listOf(f1, f2), "bad_request")
        } finally {
            f1.delete()
            f2.delete()
        }
    }

    @Test fun illegalPeerNicknameEmitsBadRequestDonePerPathWithoutProgress() = runBlocking {
        val f1 = allowedDownloadFile("badpeerpath1").apply { writeBytes(byteArrayOf(1)) }
        val f2 = allowedDownloadFile("badpeerpath2").apply { writeBytes(byteArrayOf(2)) }
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        try {
            val output = TransferTool(app, KvStore(app), "transfer_send", onEvent = { events.add(it) }).execute(
                buildJsonObject {
                    put("paths", "${f1.absolutePath},${f2.absolutePath}")
                    put("peer", "a/b")
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            assertEquals(false, TransferCodec.boolField(root, "ok"))
            assertEquals("bad_request", TransferCodec.stringField(root, "reason"))
            assertPerPathDone(events, listOf(f1, f2), "bad_request")
            assertTrue("非法 peer 不应发 progress", events.none { it.type == "transfer.progress" })
        } finally {
            f1.delete()
            f2.delete()
        }
    }

    private fun assertPerPathDone(
        events: List<TransferProgressEvent>,
        files: List<File>,
        expectedReason: String,
    ) {
        val done = events.filter { it.type == "transfer.done" }
        assertEquals("每个路径恰好一条终态 done", files.size, done.size)
        val matches = done.map { Regex("^send:([0-9a-f]{8}):(\\d+)$").matchEntire(it.key) }
        assertTrue("key 必须匹配 send:<8hex>:<idx>: ${done.map { it.key }}", matches.all { it != null })
        assertEquals("同一调用内 callId 一致", 1, matches.map { it!!.groupValues[1] }.distinct().size)
        assertEquals(files.indices.map { it.toString() }, matches.map { it!!.groupValues[2] })
        assertEquals(files.map { it.name }, done.map { it.name })
        assertTrue(done.all { it.direction == "send" && it.ok == false })
        assertTrue(done.all { it.reason == expectedReason })
        assertTrue(done.all { it.reason != null && TransferCodec.isKnownReason(it.reason!!) })
        assertTrue("前置失败不应发 progress", events.none { it.type == "transfer.progress" })
    }

    @Test fun missingFileEmitsFailedDoneWithKnownReason() = runBlocking {
        val missing = File(Environment.getExternalStorageDirectory(), "Download/missing-${System.nanoTime()}.bin")
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        val output = TransferTool(app, KvStore(app), "transfer_send", onEvent = { events.add(it) }).execute(
            buildJsonObject {
                put("host", "127.0.0.1:8978")
                put("paths", missing.absolutePath)
                put("code", "123456")
            },
        )
        val root = TransferCodec.parseJsonObject(output)
        assertEquals(false, TransferCodec.boolField(root, "ok"))
        val done = events.filter { it.type == "transfer.done" }
        assertEquals(1, done.size)
        val de = done.first()
        assertEquals(false, de.ok)
        assertEquals("send", de.direction)
        assertNotNull(de.reason)
        assertTrue(
            "reason 必须在已知词表内: ${de.reason}",
            TransferCodec.isKnownReason(de.reason!!),
        )
        assertEquals("file_not_found", de.reason)
    }
}
