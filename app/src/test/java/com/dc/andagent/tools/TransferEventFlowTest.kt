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
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** R81b-③: TransferServer 接收侧事件流（pending / accept / progress / done / reject / sha256_mismatch）。 */
class TransferEventFlowTest {

    companion object {
        val TEST_TOKEN = "0123456789abcdef".repeat(4)
        const val PAIRING_CODE = "123456"
        const val CODE_AUTH = "code:123 456"
    }

    private class Reply(val code: Int, val body: String, val json: JsonObject)

    private class Fixture(
        private val beforeDeliver: ((TransferProgressEvent) -> Unit)? = null,
        usableSpace: (() -> Long)? = null,
        stopBarrier: (() -> Unit)? = null,
    ) : AutoCloseable {
        val dir: File = Files.createTempDirectory("andagent-transfer-events").toFile()
        val events = CopyOnWriteArrayList<TransferProgressEvent>()
        private val eventMonitor = java.lang.Object()
        val server = TransferServer(
            dir,
            onHistory = {},
            usableSpace = usableSpace ?: { dir.usableSpace },
            onEvent = { event ->
                beforeDeliver?.invoke(event)
                synchronized(eventMonitor) {
                    events.add(event)
                    eventMonitor.notifyAll()
                }
            },
            stopBarrier = stopBarrier,
        ).apply {
            deviceName = "TestPhone"
            requireConfirm = true
            maxFileBytes = 64 * 1024
            selfToken = TEST_TOKEN
            pairingCode = PAIRING_CODE
        }
        var port: Int = server.start(0)
            private set
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        /** 事件由 dispatcher 异步派发：用 wait/notify 等待条件成立，不做时序猜测。 */
        fun awaitEvents(timeoutMs: Long = 5000L, predicate: () -> Boolean): Boolean {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            synchronized(eventMonitor) {
                while (!predicate()) {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) return false
                    eventMonitor.wait(remainingMs)
                }
                return true
            }
        }

        fun awaitEvent(type: String, key: String, timeoutMs: Long = 5000L): TransferProgressEvent? {
            awaitEvents(timeoutMs) { events.any { it.type == type && it.key == key } }
            return events.lastOrNull { it.type == type && it.key == key }
        }

        /** R81b-③: 同一实例 stop 后重新 start(0)，并清空旧事件便于断言新会话事件。 */
        fun restart() {
            server.stop()
            events.clear()
            port = server.start(0)
        }

        /** 并发场景：stop 仍在飞行中时直接 start(0)，仅更新测试客户端端口。 */
        fun startWhileStopping() {
            port = server.start(0)
        }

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

        fun prepare(name: String, size: Long, sha: String? = null, auth: String = CODE_AUTH): Reply {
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

        override fun close() {
            server.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test fun pendingAcceptProgressDoneFlowEmitsEventsWithoutSecrets() {
        Fixture().use { f ->
            val payload = "hello world!".toByteArray()
            val prep = f.prepare("hello.txt", payload.size.toLong())
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals("pending", TransferCodec.stringField(prep.json, "status"))

            val pe = f.awaitEvent("transfer.pending", id)
            assertNotNull("应收到 pending 事件", pe)
            pe!!
            assertTrue(f.awaitEvents { f.events.count { it.type == "transfer.pending" && it.key == id } == 1 })
            assertEquals(1, f.events.count { it.type == "transfer.pending" && it.key == id })
            assertEquals(id, pe.key)
            assertEquals("hello.txt", pe.name)
            assertEquals("receive", pe.direction)
            assertEquals(payload.size.toLong(), pe.total)
            assertEquals(0L, pe.bytes)
            assertNotNull(pe.from)

            assertTrue(f.server.accept(id))
            val accepted = f.awaitEvent("transfer.progress", id)
            assertNotNull("accept 后应收到 progress 事件", accepted)
            assertEquals("transfer.progress", accepted!!.type)
            assertEquals(id, accepted.key)
            assertEquals("receive", accepted.direction)
            assertEquals(0, accepted.percent)

            assertEquals(200, f.data(id, 0L, payload).code)
            assertEquals(200, f.complete(id).code)
            assertNotNull("完成后应收到 done 事件", f.awaitEvent("transfer.done", id))

            val progress = f.events.filter { it.type == "transfer.progress" && it.key == id }
            assertTrue("应收到至少两条 progress（accept + 数据进度）", progress.size >= 2)
            assertTrue(
                "应包含 100% 数据进度",
                progress.any { it.bytes == payload.size.toLong() && it.percent == 100 },
            )
            val done = f.events.filter { it.type == "transfer.done" && it.key == id }
            assertEquals(1, done.size)
            val de = done.first()
            assertEquals(true, de.ok)
            assertEquals(100, de.percent)
            assertEquals(payload.size.toLong(), de.bytes)
            assertEquals(payload.size.toLong(), de.total)
            assertEquals("hello.txt", de.name)
            assertNotNull(de.savedPath)
            assertTrue("savedPath 应指向落盘文件", File(de.savedPath!!).isFile)

            // 事件字段里绝不出现配对码/长期令牌（savedPath 之外的字符串）
            for (e in f.events) {
                val fields = listOf(e.type, e.key, e.name, e.direction, e.from, e.reason)
                for (s in fields) {
                    if (s == null) continue
                    assertFalse("事件泄露配对码: $s", s.contains(PAIRING_CODE))
                    assertFalse("事件泄露令牌: $s", s.contains(TEST_TOKEN))
                }
            }
            assertReceiveSessions(f)
        }
    }

    @Test fun rejectEmitsDoneWithRejectedReason() {
        Fixture().use { f ->
            val prep = f.prepare("reject.bin", 5L)
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertEquals("pending", TransferCodec.stringField(prep.json, "status"))

            assertTrue(f.server.reject(id))
            val de = f.awaitEvent("transfer.done", id)
            assertNotNull("reject 后应收到 done 事件", de)
            val done = f.events.filter { it.type == "transfer.done" && it.key == id }
            assertEquals(1, done.size)
            assertEquals(false, de!!.ok)
            assertEquals("rejected", de.reason)
            assertEquals(0L, de.bytes)
            assertEquals(5L, de.total)
            assertEquals("reject.bin", de.name)
            assertReceiveSessions(f)
        }
    }

    @Test fun sha256MismatchEmitsDoneWithReason() {
        Fixture().use { f ->
            val payload = "abcd".toByteArray()
            val prep = f.prepare("bad.bin", payload.size.toLong(), sha = "0".repeat(64))
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertTrue(f.server.accept(id))
            assertEquals(200, f.data(id, 0L, payload).code)
            val complete = f.complete(id)
            assertEquals(422, complete.code)

            val de = f.awaitEvent("transfer.done", id)
            assertNotNull("sha256_mismatch 后应收到 done 事件", de)
            val done = f.events.filter { it.type == "transfer.done" && it.key == id }
            assertEquals(1, done.size)
            assertEquals(false, de!!.ok)
            assertEquals("sha256_mismatch", de.reason)
            assertEquals(payload.size.toLong(), de.bytes)
            assertEquals(payload.size.toLong(), de.total)
            assertReceiveSessions(f)
        }
    }

    @Test fun acceptProgressIsDeliveredBeforeDoneUnderInterleaving() {
        val sinkEntered = CountDownLatch(1)
        val releaseSink = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        Fixture(beforeDeliver = { event ->
            if (event.type == "transfer.progress" && event.percent == 0 && event.bytes == 0L &&
                blockOnce.compareAndSet(true, false)
            ) {
                sinkEntered.countDown()
                releaseSink.await(5, TimeUnit.SECONDS)
            }
        }).use { f ->
            val payload = "hello world!".toByteArray()
            val prep = f.prepare("order.txt", payload.size.toLong())
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", id))

            val accepted = AtomicReference(false)
            val acceptThread = Thread({ accepted.set(f.server.accept(id)) }, "test-accept")
            acceptThread.start()
            try {
                assertTrue("sink 应进入 accept 的 progress 事件", sinkEntered.await(5, TimeUnit.SECONDS))
                assertEquals(200, f.data(id, 0L, payload).code)
                assertEquals(200, f.complete(id).code)
            } finally {
                releaseSink.countDown()
                acceptThread.join(5000L)
            }
            assertTrue(accepted.get())
            assertNotNull(f.awaitEvent("transfer.done", id))

            val forKey = f.events.filter { it.key == id }
            assertEquals("transfer.done", forKey.last().type)
            val doneIndex = forKey.indexOfLast { it.type == "transfer.done" }
            val acceptProgressIndex = forKey.indexOfFirst {
                it.type == "transfer.progress" && it.percent == 0 && it.bytes == 0L
            }
            assertTrue("accept progress 必须存在", acceptProgressIndex >= 0)
            assertTrue("accept progress 必须在 done 之前", acceptProgressIndex < doneIndex)
            assertTrue("done 必须是该 key 最后一条", forKey.drop(doneIndex + 1).isEmpty())
            assertReceiveSessions(f)
        }
    }

    @Test fun prepareRejectedKeyEmitsNoProgressEvent() {
        Fixture().use { f ->
            val prep = f.prepare("rej.bin", 7L)
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", id))
            assertTrue(f.server.reject(id))
            assertNotNull(f.awaitEvent("transfer.done", id))

            val again = f.prepare("rej.bin", 7L)
            assertEquals(403, again.code)
            // FIFO 屏障：sentinel 的 pending 事件送达后，rejected prepare 若曾入队事件也必已送达。
            val sentinel = f.prepare("sentinel-rej-${System.nanoTime()}.bin", 1L)
            assertEquals(200, sentinel.code)
            val sid = TransferCodec.stringField(sentinel.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", sid))
            assertTrue(
                "rejected prepare 不得产生 transfer.progress",
                f.events.none { it.type == "transfer.progress" && it.key == id },
            )
            assertEquals("rejected prepare 不得产生任何事件", 2, f.events.count { it.key == id })
            assertEquals("sentinel 只应产生一条 pending 事件", 1, f.events.count { it.key == sid })
            assertReceiveSessions(f)
        }
    }

    @Test fun acceptRejectNonPendingReturnsFalseWithoutEvents() {
        Fixture().use { f ->
            // ready：accept 之后重复 accept/reject
            val readyPrep = f.prepare("ready.bin", 3L)
            val readyId = TransferCodec.stringField(readyPrep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", readyId))
            assertTrue(f.server.accept(readyId))
            assertNotNull(f.awaitEvent("transfer.progress", readyId))
            val afterAccept = f.events.size
            assertFalse(f.server.accept(readyId))
            assertFalse(f.server.reject(readyId))
            val s1 = f.prepare("sentinel-ready-${System.nanoTime()}.bin", 1L)
            val s1id = TransferCodec.stringField(s1.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", s1id))
            assertEquals("ready 状态重复操作不得产生事件", afterAccept + 1, f.events.size)

            // rejected：reject 之后重复 accept/reject
            val rejPrep = f.prepare("rejected2.bin", 4L)
            val rejId = TransferCodec.stringField(rejPrep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", rejId))
            assertTrue(f.server.reject(rejId))
            assertNotNull(f.awaitEvent("transfer.done", rejId))
            val afterReject = f.events.size
            assertFalse(f.server.accept(rejId))
            assertFalse(f.server.reject(rejId))
            val s2 = f.prepare("sentinel-rejected-${System.nanoTime()}.bin", 1L)
            val s2id = TransferCodec.stringField(s2.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", s2id))
            assertEquals("rejected 状态重复操作不得产生事件", afterReject + 1, f.events.size)

            // done：完成后 accept/reject
            val payload = "abc".toByteArray()
            val donePrep = f.prepare("done.bin", payload.size.toLong())
            val doneId = TransferCodec.stringField(donePrep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", doneId))
            assertTrue(f.server.accept(doneId))
            assertEquals(200, f.data(doneId, 0L, payload).code)
            assertEquals(200, f.complete(doneId).code)
            assertNotNull(f.awaitEvent("transfer.done", doneId))
            val afterDone = f.events.size
            assertFalse(f.server.accept(doneId))
            assertFalse(f.server.reject(doneId))
            val s3 = f.prepare("sentinel-done-${System.nanoTime()}.bin", 1L)
            val s3id = TransferCodec.stringField(s3.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", s3id))
            assertEquals("done 状态重复操作不得产生事件", afterDone + 1, f.events.size)
            assertReceiveSessions(f)
        }
    }

    @Test fun sizeMismatchEmitsDoneWithReason() {
        Fixture().use { f ->
            val prep = f.prepare("short.bin", 10L)
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", id))
            assertTrue(f.server.accept(id))
            assertNotNull(f.awaitEvent("transfer.progress", id))
            val partial = "abcd".toByteArray()
            assertEquals(200, f.data(id, 0L, partial).code)
            val complete = f.complete(id)
            assertEquals(422, complete.code)

            val de = f.awaitEvent("transfer.done", id)
            assertNotNull("size_mismatch 后应收到 done 事件", de)
            assertEquals(false, de!!.ok)
            assertEquals("size_mismatch", de.reason)
            assertEquals(partial.size.toLong(), de.bytes)
            assertEquals(10L, de.total)
            assertReceiveSessions(f)
        }
    }

    private fun assertReceiveSessions(f: Fixture) {
        val tag = f.server.sessionTag
        assertTrue("sessionTag 应为 16 位小写 hex: $tag", Regex("^[0-9a-f]{16}$").matches(tag))
        assertTrue("应有接收侧事件", f.events.isNotEmpty())
        for (e in f.events) {
            assertEquals("接收侧事件必须带当前会话标签", tag, e.session)
            assertTrue("session 不得为空", e.session.isNotEmpty())
            assertNotEquals("session 不得等于配对码", PAIRING_CODE, e.session)
            assertNotEquals("session 不得等于长期令牌", TEST_TOKEN, e.session)
        }
    }

    @Test fun restartRejectsOldSessionTagAndAcceptsNewPending() {
        Fixture().use { f ->
            val prep = f.prepare("same.bin", 4L)
            assertEquals(200, prep.code)
            val oldId = TransferCodec.stringField(prep.json, "id")!!
            val oldTag = f.server.sessionTag
            assertTrue(oldTag.matches(Regex("^[0-9a-f]{16}$")))
            assertNotNull(f.awaitEvent("transfer.pending", oldId))
            assertReceiveSessions(f)

            f.restart()
            val newTag = f.server.sessionTag
            assertTrue(newTag.matches(Regex("^[0-9a-f]{16}$")))
            assertNotEquals("重启后会话标签必须变化", oldTag, newTag)
            assertEquals("旧会话标签必须被拒绝", "stale", f.server.resolvePendingForSession(oldId, oldTag, true))

            // 同名同大小同摘要文件复用确定性 id：旧标签 stale，新标签可操作。
            val prep2 = f.prepare("same.bin", 4L)
            assertEquals(200, prep2.code)
            val newId = TransferCodec.stringField(prep2.json, "id")!!
            assertEquals(oldId, newId)
            val pending = f.awaitEvent("transfer.pending", newId)
            assertNotNull("重启后新 dispatcher 应继续发事件", pending)
            assertEquals(newTag, pending!!.session)
            assertEquals("ok", f.server.resolvePendingForSession(newId, newTag, true))
            assertNotNull(f.awaitEvent("transfer.progress", newId))
            assertReceiveSessions(f)
        }
    }

    @Test fun stopInFlightDoesNotClobberNewSession() {
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val barrierOnce = AtomicBoolean(true)
        val stopBarrier: () -> Unit = {
            if (barrierOnce.compareAndSet(true, false)) {
                stopEntered.countDown()
                releaseStop.await(5, TimeUnit.SECONDS)
            }
        }
        Fixture(stopBarrier = stopBarrier).use { f ->
            val oldPrep = f.prepare("same-stop.bin", 4L)
            assertEquals(200, oldPrep.code)
            val oldId = TransferCodec.stringField(oldPrep.json, "id")!!
            val oldTag = f.server.sessionTag
            assertNotNull(f.awaitEvent("transfer.pending", oldId))

            val stopError = AtomicReference<Throwable?>(null)
            val stopFinished = CountDownLatch(1)
            val stopper = Thread({
                try {
                    f.server.stop()
                } catch (e: Throwable) {
                    stopError.set(e)
                } finally {
                    stopFinished.countDown()
                }
            }, "test-stop-in-flight")
            stopper.start()

            var newTag = ""
            var newId = ""
            try {
                assertTrue("stop 应到达 barrier", stopEntered.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + 5_000_000_000L
                while (f.server.isRunning) {
                    if (System.nanoTime() > deadline) throw AssertionError("等待旧服务停止超时")
                    Thread.sleep(5L)
                }
                f.startWhileStopping()
                newTag = f.server.sessionTag
                assertNotEquals("重启后会话标签必须变化", oldTag, newTag)
                f.events.clear()

                val newPrep = f.prepare("same-stop.bin", 4L)
                assertEquals(200, newPrep.code)
                newId = TransferCodec.stringField(newPrep.json, "id")!!
                assertEquals(oldId, newId)
                val pending = f.awaitEvent("transfer.pending", newId)
                assertNotNull("新会话 dispatcher 应送达 pending（未被旧 stop 关闭）", pending)
                assertEquals(newTag, pending!!.session)

                val beforeRelease = f.req("GET", "/v1/status?id=$newId", CODE_AUTH)
                assertEquals(200, beforeRelease.code)
                assertEquals("pending", TransferCodec.stringField(beforeRelease.json, "status"))
            } finally {
                releaseStop.countDown()
            }
            assertTrue("旧 stop 应在超时内结束", stopFinished.await(5, TimeUnit.SECONDS))
            stopper.join(5000L)
            assertFalse("旧 stop 线程不得卡死", stopper.isAlive)
            assertNull("旧 stop 不应抛异常", stopError.get())

            val afterRelease = f.req("GET", "/v1/status?id=$newId", CODE_AUTH)
            assertEquals(200, afterRelease.code)
            assertEquals("pending", TransferCodec.stringField(afterRelease.json, "status"))
            assertEquals("ok", f.server.resolvePendingForSession(newId, newTag, true))
            val progress = f.awaitEvent("transfer.progress", newId)
            assertNotNull("新会话后续 accept 应送达 progress", progress)
            assertEquals(newTag, progress!!.session)
            assertReceiveSessions(f)
        }
    }

    @Test fun resolvePendingForSessionWrongTagForExistingStateIsStale() {
        Fixture().use { f ->
            val first = f.prepare("owned.bin", 3L)
            assertEquals(200, first.code)
            val id0 = TransferCodec.stringField(first.json, "id")!!
            val oldTag = f.server.sessionTag
            assertNotNull(f.awaitEvent("transfer.pending", id0))
            f.restart()
            val newTag = f.server.sessionTag
            val prep = f.prepare("owned.bin", 3L)
            assertEquals(200, prep.code)
            val newId = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(id0, newId)
            assertNotNull(f.awaitEvent("transfer.pending", newId))

            // id 存在且属于新会话，但传入旧会话 tag 必须 stale，且不得迁移状态。
            assertEquals("stale", f.server.resolvePendingForSession(newId, oldTag, true))
            assertEquals("stale", f.server.resolvePendingForSession(newId, oldTag, false))
            val status = f.req("GET", "/v1/status?id=$newId", CODE_AUTH)
            assertEquals(200, status.code)
            assertEquals("pending", TransferCodec.stringField(status.json, "status"))
            assertEquals("ok", f.server.resolvePendingForSession(newId, newTag, true))
            val progress = f.awaitEvent("transfer.progress", newId)
            assertNotNull(progress)
            assertEquals(newTag, progress!!.session)
            assertReceiveSessions(f)
        }
    }

    @Test fun concurrentOldSessionResolveAllStaleAndStateUnchanged() {
        Fixture().use { f ->
            val oldPrep = f.prepare("race-resolve.bin", 4L)
            assertEquals(200, oldPrep.code)
            val oldId = TransferCodec.stringField(oldPrep.json, "id")!!
            val oldTag = f.server.sessionTag
            assertNotNull(f.awaitEvent("transfer.pending", oldId))
            f.restart()
            val newTag = f.server.sessionTag
            val prep = f.prepare("race-resolve.bin", 4L)
            assertEquals(200, prep.code)
            val newId = TransferCodec.stringField(prep.json, "id")!!
            assertEquals(oldId, newId)
            assertNotNull(f.awaitEvent("transfer.pending", newId))

            val threads = 8
            val gate = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val results = ConcurrentLinkedQueue<String>()
            val errors = ConcurrentLinkedQueue<Throwable>()
            val workers = (0 until threads).map { i ->
                Thread({
                    try {
                        gate.await(5, TimeUnit.SECONDS)
                        results.add(f.server.resolvePendingForSession(newId, oldTag, true))
                    } catch (e: Throwable) {
                        errors.add(e)
                    } finally {
                        done.countDown()
                    }
                }, "test-resolve-$i").apply { start() }
            }
            gate.countDown()
            assertTrue("所有并发 resolve 应在超时内完成", done.await(5, TimeUnit.SECONDS))
            for (t in workers) {
                t.join(5000L)
                assertFalse("并发 resolve 线程不得卡死", t.isAlive)
            }
            assertTrue("并发调用不得抛异常: $errors", errors.isEmpty())
            assertEquals(threads, results.size)
            for (r in results) assertEquals("stale", r)

            val status = f.req("GET", "/v1/status?id=$newId", CODE_AUTH)
            assertEquals(200, status.code)
            assertEquals("pending", TransferCodec.stringField(status.json, "status"))
            assertEquals("ok", f.server.resolvePendingForSession(newId, newTag, true))
            val progress = f.awaitEvent("transfer.progress", newId)
            assertNotNull("新 tag 放行后应产生 progress", progress)
            assertEquals(newTag, progress!!.session)
            assertReceiveSessions(f)
        }
    }

    @Test fun noSpaceMidTransferEmitsDoneAndClearsState() {
        val space = AtomicLong(100L * 1024 * 1024)
        Fixture(usableSpace = { space.get() }).use { f ->
            val payload = "abcdefgh".toByteArray()
            val prep = f.prepare("nospace.bin", payload.size.toLong())
            assertEquals(200, prep.code)
            val id = TransferCodec.stringField(prep.json, "id")!!
            assertNotNull(f.awaitEvent("transfer.pending", id))
            assertTrue(f.server.accept(id))
            assertNotNull(f.awaitEvent("transfer.progress", id))
            assertEquals(200, f.data(id, 0L, payload.copyOfRange(0, 4)).code)

            space.set(0L)
            val second = f.data(id, 4L, payload.copyOfRange(4, 8))
            assertEquals(507, second.code)
            val de = f.awaitEvent("transfer.done", id)
            assertNotNull("空间不足应发终态 done", de)
            assertEquals(false, de!!.ok)
            assertEquals("no_space", de.reason)
            assertEquals(4L, de.bytes)
            assertEquals(8L, de.total)
            assertEquals(50, de.percent)
            assertEquals(f.server.sessionTag, de.session)
            assertTrue(
                "不得出现 100% 成功 done",
                f.events.none { it.type == "transfer.done" && it.ok == true && it.key == id },
            )

            val status = f.req("GET", "/v1/status?id=$id", CODE_AUTH)
            assertEquals(200, status.code)
            assertEquals("unknown", TransferCodec.stringField(status.json, "status"))
            assertReceiveSessions(f)
        }
    }
}
