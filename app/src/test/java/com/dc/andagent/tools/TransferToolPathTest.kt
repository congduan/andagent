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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** R81a 收口轮必修①: 发送端外发文件白名单（canonical 解析 + 目录边界 + 无网络请求）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransferToolPathTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    private fun withRecordingServer(block: (port: Int, connections: AtomicInteger) -> Unit) {
        val srv = ServerSocket(0)
        val connections = AtomicInteger(0)
        val thread = Thread({
            while (!srv.isClosed) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                connections.incrementAndGet()
                runCatching { client.close() }
            }
        }, "path-recording-server").apply { isDaemon = true }
        thread.start()
        try {
            block(srv.localPort, connections)
        } finally {
            srv.close()
            thread.join(3000L)
        }
    }

    private fun sendSingle(port: Int, path: String): JsonObject = runBlocking {
        val output = TransferTool(app, KvStore(app), "transfer_send").execute(
            buildJsonObject {
                put("host", "127.0.0.1:$port")
                put("paths", path)
                put("code", "123456")
            },
        )
        val root = TransferCodec.parseJsonObject(output)
        assertFalse("root ok 应为 false", TransferCodec.boolField(root, "ok") == true)
        (root["results"] as JsonArray).first() as JsonObject
    }

    @Test fun privateAppFileIsRejectedWithoutAnyConnection() = runBlocking {
        val privateFile = File(app.filesDir, "shared_prefs/prefs.xml").apply {
            parentFile?.mkdirs()
            writeText("<map/>")
        }
        try {
            withRecordingServer { port, connections ->
                val first = sendSingle(port, privateFile.absolutePath)
                assertEquals(false, TransferCodec.boolField(first, "ok"))
                assertEquals("path_not_allowed", TransferCodec.stringField(first, "reason"))
                assertEquals("拒绝项不得发起任何网络连接", 0, connections.get())
            }
        } finally {
            privateFile.delete()
        }
    }

    @Test fun dotDotTraversalOutOfAllowedRootsIsRejected() = runBlocking {
        val transfers = File(app.filesDir, "transfers").apply { mkdirs() }
        val secret = File(app.filesDir, "secret.txt").apply { writeText("secret") }
        val privateTarget = File(app.filesDir, "shared_prefs/traversal.xml").apply {
            parentFile?.mkdirs()
            writeText("private")
        }
        val download = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        val escapedExternal = File(download, "../".repeat(64) + privateTarget.absolutePath.trimStart('/'))
        val traversalPath = File(transfers, "../secret.txt").absolutePath
        try {
            withRecordingServer { port, connections ->
                for (path in listOf(traversalPath, escapedExternal.absolutePath)) {
                    val first = sendSingle(port, path)
                    assertEquals("path=$path", false, TransferCodec.boolField(first, "ok"))
                    assertEquals("path=$path", "path_not_allowed", TransferCodec.stringField(first, "reason"))
                }
                assertEquals("穿越项不得发起任何网络连接", 0, connections.get())
            }
        } finally {
            secret.delete()
            privateTarget.delete()
        }
    }

    @Test fun symlinkEscapingSharedStorageIsRejected() = runBlocking {
        val privateTarget = File(app.filesDir, "shared_prefs/symlink-secret.xml").apply {
            parentFile?.mkdirs()
            writeText("private")
        }
        val download = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        val link = File(download, "link-${System.nanoTime()}.xml")
        Files.createSymbolicLink(link.toPath(), privateTarget.toPath())
        try {
            withRecordingServer { port, connections ->
                val first = sendSingle(port, link.absolutePath)
                assertEquals(false, TransferCodec.boolField(first, "ok"))
                assertEquals("path_not_allowed", TransferCodec.stringField(first, "reason"))
                assertEquals("符号链接越界不得发起任何网络连接", 0, connections.get())
            }
        } finally {
            Files.deleteIfExists(link.toPath())
            privateTarget.delete()
        }
    }

    @Test fun canonicalAllowedFileUsesSeparatorBoundaryAndTransfersSubdirOnly() {
        val root = Files.createTempDirectory("transfer-whitelist").toFile()
        try {
            val download = File(root, "Download").apply { mkdirs() }
            val transfers = File(root, "files/transfers").apply { mkdirs() }
            val roots = listOf(download, transfers)
            assertEquals(
                File(download, "ok.txt").canonicalFile,
                TransferCodec.canonicalAllowedFile(File(download, "ok.txt"), roots),
            )
            assertEquals(
                File(transfers, "ok.txt").canonicalFile,
                TransferCodec.canonicalAllowedFile(File(transfers, "ok.txt"), roots),
            )
            assertEquals(
                null,
                TransferCodec.canonicalAllowedFile(File(root, "Download2/evil.txt"), roots),
            )
            assertEquals(
                null,
                TransferCodec.canonicalAllowedFile(File(root, "files/secret.txt"), roots),
            )
            assertEquals(
                null,
                TransferCodec.canonicalAllowedFile(File(transfers, "../secret.txt"), roots),
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
