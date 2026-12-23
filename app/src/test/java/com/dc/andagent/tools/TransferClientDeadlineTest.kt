package com.dc.andagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket

/** R81a 收口轮必修④: 客户端上传/等待确认的 callTimeout 绝对期限。 */
class TransferClientDeadlineTest {
    private val auth = "code:123456"

    private fun writeJson(socket: Socket, body: String, status: Int = 200) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val phrase = if (status == 200) "OK" else "Error"
        val head = "HTTP/1.1 $status $phrase\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
        socket.getOutputStream().write(payload)
        socket.getOutputStream().flush()
    }

    private fun withFakeServer(handler: (Socket, String) -> Unit, block: (Int) -> Unit) {
        val srv = ServerSocket(0)
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                Thread {
                    try {
                        client.soTimeout = 5000
                        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val requestLine = reader.readLine() ?: return@Thread
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        for (i in 0 until contentLength) {
                            if (reader.read() < 0) break
                        }
                        handler(client, requestLine.split(' ').getOrNull(1).orEmpty())
                    } catch (_: Exception) {
                        // client cancelled / closed
                    } finally {
                        runCatching { client.close() }
                    }
                }.apply { isDaemon = true }.start()
            }
        }, "client-deadline-fake-server").apply { isDaemon = true }
        thread.start()
        try {
            block(srv.localPort)
        } finally {
            srv.close()
            thread.join(3000L)
        }
    }

    @Test fun slowDataResponseHitsCallTimeoutAndReturnsTimeout() {
        val file = File.createTempFile("client-deadline-upload", ".bin")
        file.writeBytes(ByteArray(256) { (it % 251).toByte() })
        try {
            withFakeServer({ socket, target ->
                when {
                    target.startsWith("/v1/prepare") ->
                        writeJson(socket, """{"ok":true,"id":"abcdef0123456789","status":"ready","resumeOffset":0}""")
                    target.startsWith("/v1/data") -> Thread.sleep(1500L)
                    else -> writeJson(socket, """{"ok":true}""")
                }
            }) { port ->
                val started = System.currentTimeMillis()
                val result = TransferClient().send(
                    file,
                    "127.0.0.1",
                    port,
                    auth,
                    waitConfirmMs = 0L,
                    timeoutMs = 800L,
                )
                val elapsed = System.currentTimeMillis() - started
                assertFalse(result.ok)
                assertEquals("timeout", result.reason)
                assertTrue("elapsed=${elapsed}ms 应远小于 15s readTimeout", elapsed < 3000L)
            }
        } finally {
            file.delete()
        }
    }

    @Test fun stalledStatusPollReturnsPendingTimeoutWithinBudget() {
        val file = File.createTempFile("client-deadline-pending", ".bin")
        file.writeText("needs confirm")
        try {
            withFakeServer({ socket, target ->
                when {
                    target.startsWith("/v1/prepare") ->
                        writeJson(socket, """{"ok":true,"id":"abcdef0123456789","status":"pending","resumeOffset":0}""")
                    target.startsWith("/v1/status") -> Thread.sleep(1500L)
                    else -> writeJson(socket, """{"ok":true}""")
                }
            }) { port ->
                val started = System.currentTimeMillis()
                val result = TransferClient().send(
                    file,
                    "127.0.0.1",
                    port,
                    auth,
                    waitConfirmMs = 800L,
                    timeoutMs = 800L,
                )
                val elapsed = System.currentTimeMillis() - started
                assertFalse(result.ok)
                assertEquals("pending_timeout", result.reason)
                assertTrue("elapsed=${elapsed}ms 应在确认预算内返回", elapsed < 3000L)
            }
        } finally {
            file.delete()
        }
    }
}
