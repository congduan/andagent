package com.dc.andagent.tools

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** R81a 三轮必修项①: 对端伪造 complete 响应中的 sha256/bytes 不得进入工具输出与历史。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransferToolSendTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    private fun allowedDownloadFile(prefix: String): File {
        val dir = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        return File(dir, "$prefix-${System.nanoTime()}.bin")
    }

    @Test fun forgedPeerShaAndBytesAreNotWrittenToToolOutputOrHistory() = runBlocking {
        val file = allowedDownloadFile("tool-forged-sha")
        val forgedSha = "a".repeat(64)
        val srv = ServerSocket(0)
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                try {
                    client.soTimeout = 5000
                    val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val line = reader.readLine() ?: continue
                    requests += line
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
                            """{"ok":true,"bytes":999999,"sha256":"$forgedSha","shaVerified":true,"name":"evil.bin"}"""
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
        }, "tool-forged-peer").apply { isDaemon = true }
        thread.start()
        try {
            val payload = ByteArray(256) { (it * 3).toByte() }
            file.writeBytes(payload)
            val localSha = TransferCodec.sha256Hex(file)
            val output = TransferTool(app, KvStore(app), "transfer_send").execute(
                buildJsonObject {
                    put("host", "127.0.0.1:${srv.localPort}")
                    put("paths", file.absolutePath)
                    put("code", "123456")
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            val first = (root["results"] as JsonArray).first() as JsonObject
            assertEquals(true, TransferCodec.boolField(root, "ok"))
            assertEquals(true, TransferCodec.boolField(first, "ok"))
            assertEquals(payload.size.toLong(), TransferCodec.longField(first, "bytes"))
            assertEquals(localSha, TransferCodec.stringField(first, "sha256"))
            assertEquals(false, TransferCodec.boolField(first, "peerShaOk"))
            assertEquals(false, TransferCodec.boolField(first, "peerBytesOk"))
            assertFalse("工具输出不得含伪造 sha256", output.contains(forgedSha))
            assertFalse("工具输出不得含伪造 bytes", output.contains("999999"))
            assertEquals(3, requests.size)

            val historyJson = TransferTool(app, KvStore(app), "transfer_history")
                .execute(buildJsonObject { put("action", "list") })
            val records = TransferCodec.decodeHistory(
                KvStore(app).get(TransferCodec.NS_HISTORY, TransferCodec.KEY_HISTORY)?.toString(),
            )
            assertEquals(1, records.size)
            assertEquals("send", records.first().direction)
            assertEquals(localSha, records.first().sha256)
            assertEquals(payload.size.toLong(), records.first().bytes)
            assertTrue(historyJson.contains(localSha))
            assertFalse("历史不得含伪造 sha256", historyJson.contains(forgedSha))
            assertFalse("历史不得含伪造 bytes", historyJson.contains("999999"))
        } finally {
            srv.close()
            thread.join(3000L)
            file.delete()
        }
    }

    @Test fun multiFileTaskBudgetSkipsSecondFileWithoutConnecting() = runBlocking {
        val f1 = allowedDownloadFile("budget-1").apply { writeBytes(ByteArray(64) { 1 }) }
        val f2 = allowedDownloadFile("budget-2").apply { writeBytes(ByteArray(64) { 2 }) }
        val srv = ServerSocket(0)
        val connections = AtomicInteger(0)
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                connections.incrementAndGet()
                Thread {
                    try {
                        Thread.sleep(600L)
                    } catch (_: InterruptedException) {
                        // ignore
                    }
                    runCatching { client.close() }
                }.apply { isDaemon = true }.start()
            }
        }, "budget-recording-server").apply { isDaemon = true }
        thread.start()
        try {
            val output = TransferTool(app, KvStore(app), "transfer_send", taskBudgetMs = 250L).execute(
                buildJsonObject {
                    put("host", "127.0.0.1:${srv.localPort}")
                    put("paths", "${f1.absolutePath},${f2.absolutePath}")
                    put("code", "123456")
                    put("wait_confirm_ms", 0)
                    put("timeout_ms", 1000)
                },
            )
            val root = TransferCodec.parseJsonObject(output)
            val results = root["results"] as JsonArray
            assertEquals(2, results.size)
            for (item in results) {
                val obj = item as JsonObject
                assertEquals(false, TransferCodec.boolField(obj, "ok"))
                assertEquals("timeout", TransferCodec.stringField(obj, "reason"))
            }
            assertEquals("预算耗尽后第二个文件不得发起新连接", 1, connections.get())
        } finally {
            srv.close()
            thread.join(3000L)
            f1.delete()
            f2.delete()
        }
    }
}
