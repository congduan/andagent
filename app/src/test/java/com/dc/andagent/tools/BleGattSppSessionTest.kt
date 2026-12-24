package com.dc.andagent.tools

import android.bluetooth.BluetoothGatt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * R152：蓝牙长会话健壮性纯 JVM 单测（不引 Robolectric、不触碰 Android 框架方法）。
 * 覆盖 BoundedDropQueue 有界丢弃语义、SppSession 的 EOF / 瞬态 IO / 本地 close / 队列满
 * 丢弃计数，以及 GattNotifySession 断连字段默认值与可写性。
 */
class BleGattSppSessionTest {

    /* --------------------------- BoundedDropQueue --------------------------- */

    @Test
    fun boundedQueueDropsNewWhenFullAndKeepsTimeOrder() {
        val q = BoundedDropQueue<String>(2)
        assertTrue(q.offer("a"))
        assertTrue(q.offer("b"))
        assertFalse("满队列丢新", q.offer("c"))
        assertEquals(1, q.dropped())
        assertEquals(2, q.size())
        assertEquals("a", q.pollNow())
        assertEquals("b", q.pollNow())
        assertNull(q.pollNow())
    }

    @Test
    fun pollWithZeroTimeoutReturnsImmediately() {
        val q = BoundedDropQueue<String>(4)
        val start = System.nanoTime()
        assertNull(q.poll(0))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue("poll(0) 应立即返回，实际 ${elapsedMs}ms", elapsedMs < 200)
    }

    @Test
    fun drainToReturnsCountAndContent() {
        val q = BoundedDropQueue<String>(4)
        assertTrue(q.offer("x"))
        assertTrue(q.offer("y"))
        val out = mutableListOf<String>()
        assertEquals(2, q.drainTo(out))
        assertEquals(listOf("x", "y"), out)
        assertEquals(0, q.size())
    }

    @Test
    fun nonPositiveCapacityIsClampedToOne() {
        val zero = BoundedDropQueue<String>(0)
        assertTrue(zero.offer("a"))
        assertFalse(zero.offer("b"))
        assertEquals(1, zero.dropped())
        assertEquals(1, zero.size())

        val negative = BoundedDropQueue<String>(-5)
        assertTrue(negative.offer("a"))
        assertFalse(negative.offer("b"))
        assertEquals(1, negative.dropped())
    }

    /* ------------------- R152f（review 必修 2）：队列唤醒 ------------------- */

    @Test
    fun wakeWaitersWakesBlockedPollWithin500ms() {
        val q = BoundedDropQueue<String>(4)
        val epoch = q.wakeEpoch()
        val result = AtomicReference<String?>()
        val started = CountDownLatch(1)
        val waiter = Thread {
            started.countDown()
            result.set(q.poll(5000, epoch))
        }
        waiter.start()
        assertTrue("等待线程应启动", started.await(1, TimeUnit.SECONDS))
        // 短暂让出 CPU 使 poll 进入 await（即使已错过也由 epoch 检查兜底立即返回）。
        Thread.sleep(50)
        val start = System.nanoTime()
        q.wakeWaiters()
        waiter.join(1000)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertFalse("wakeWaiters 应唤醒阻塞 poll", waiter.isAlive)
        assertNull("空队列唤醒应返回 null", result.get())
        assertTrue("应在 <500ms 内返回，实际 ${elapsedMs}ms", elapsedMs < 500)
    }

    @Test
    fun wakeBetweenEpochSnapshotAndPollReturnsImmediately() {
        val q = BoundedDropQueue<String>(4)
        val epoch = q.wakeEpoch()
        q.wakeWaiters()   // wake 发生在 poll 入口之前
        val start = System.nanoTime()
        assertNull(q.poll(5000, epoch))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue("旧 epoch 的 poll 应立即返回，实际 ${elapsedMs}ms", elapsedMs < 500)
    }

    /* ------------------------------ SppSession ------------------------------ */

    @Test
    fun sppSessionMarksDeadOnEofAndKeepsQueuedData() {
        val transport = FakeSppTransport()
        val session = SppSession("AA:BB:CC:DD:EE:FF", transport)
        transport.push(ReadAction.Data("hi".toByteArray()))
        transport.push(ReadAction.Eof)
        awaitTrue { session.dead }
        assertEquals("eof", session.deadReason)
        assertNotNull(session.deadAtMs)
        val chunk = session.queue.poll(1000)
        assertNotNull("EOF 前已入队的数据仍可读出", chunk)
        assertEquals("hi", String(chunk!!))
        session.close()
    }

    @Test
    fun transientIoErrorsDoNotKillSessionButThreeConsecutiveDo() {
        val transport = FakeSppTransport()
        val session = SppSession("AA:BB:CC:DD:EE:FF", transport)
        transport.push(ReadAction.Error)
        transport.push(ReadAction.Error)
        transport.push(ReadAction.Data("abc".toByteArray()))
        val chunk = session.queue.poll(2000)
        assertNotNull("连续 2 次瞬态异常后应继续读到数据", chunk)
        assertEquals("abc", String(chunk!!))
        assertFalse(session.dead)
        assertNull(session.deadReason)

        transport.push(ReadAction.Error)
        transport.push(ReadAction.Error)
        transport.push(ReadAction.Error)
        awaitTrue { session.dead }
        assertEquals("io_error", session.deadReason)
        assertNotNull(session.deadAtMs)
        session.close()
    }

    @Test
    fun localCloseDoesNotMarkDead() {
        val transport = FakeSppTransport()
        val session = SppSession("AA:BB:CC:DD:EE:FF", transport)
        // R152f（review 必修）：用 latch 确定性等待读线程进入 read 与 close 完成。
        assertTrue("读线程应进入 read", transport.readStarted.await(2, TimeUnit.SECONDS))
        session.close()
        assertTrue("transport.close 应被调用", transport.closedLatch.await(2, TimeUnit.SECONDS))
        // 仅作读线程退出的最后兜底（主判据是上面的 latch）。
        Thread.sleep(50)
        assertFalse(session.dead)
        assertNull(session.deadReason)
        assertNull(session.deadAtMs)
    }

    @Test
    fun sppSessionEofWakesBlockedPoll() {
        val transport = FakeSppTransport()
        val session = SppSession("AA:BB:CC:DD:EE:FF", transport)
        val epoch = session.queue.wakeEpoch()
        val result = AtomicReference<ByteArray?>()
        val started = CountDownLatch(1)
        val waiter = Thread {
            started.countDown()
            result.set(session.queue.poll(5000, epoch))
        }
        waiter.start()
        assertTrue("等待线程应启动", started.await(1, TimeUnit.SECONDS))
        Thread.sleep(50)
        val start = System.nanoTime()
        transport.push(ReadAction.Eof)
        waiter.join(1000)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertFalse("对端 EOF 判死应唤醒阻塞 poll", waiter.isAlive)
        assertNull("空队列唤醒应返回 null", result.get())
        assertTrue("应在 <500ms 内返回，实际 ${elapsedMs}ms", elapsedMs < 500)
        awaitTrue { session.dead }
        assertTrue(session.dead)
        session.close()
    }

    @Test
    fun sppWriteThrowsDisconnectedAfterReaderMarksDead() {
        val transport = FakeSppTransport()
        val session = SppSession("AA:BB:CC:DD:EE:FF", transport)
        transport.push(ReadAction.Eof)
        awaitTrue { session.dead }
        val err = assertThrows(SppDisconnectedException::class.java) {
            session.write("x".toByteArray())
        }
        assertEquals("eof", err.reason)
        assertTrue(err.message!!.contains("SPP 会话已断开"))
        session.close()
    }

    @Test
    fun sppQueueFullCountsDropped() {
        val transport = FakeSppTransport()
        val q = BoundedDropQueue<ByteArray>(2)
        val session = SppSession("AA:BB:CC:DD:EE:FF", transport, q)
        transport.push(ReadAction.Data(byteArrayOf(1)))
        transport.push(ReadAction.Data(byteArrayOf(2)))
        transport.push(ReadAction.Data(byteArrayOf(3)))
        transport.push(ReadAction.Data(byteArrayOf(4)))
        awaitTrue { q.size() == 2 && q.dropped() == 2 }
        assertEquals(2, q.dropped())
        assertEquals(2, q.size())
        session.close()
    }

    /* --------------------------- GattNotifySession -------------------------- */

    @Test
    fun gattNotifySessionDisconnectFieldsDefaultAndWritable() {
        val session = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        assertNull(session.disconnectedAtMs)
        assertNull(session.disconnectStatus)
        assertTrue(session.active.get())
        assertEquals(0, session.queue.dropped())
        repeat(NOTIFY_QUEUE_CAPACITY) {
            assertTrue(session.queue.offer(NotifiedValue(byteArrayOf(1), it.toLong())))
        }
        assertFalse(session.queue.offer(NotifiedValue(byteArrayOf(1), 0L)))
        assertEquals(1, session.queue.dropped())

        session.markDisconnected(1234L, 8)
        assertEquals(1234L, session.disconnectedAtMs)
        assertEquals(8, session.disconnectStatus)
        assertFalse(session.active.get())
    }

    @Test
    fun gattNotifySessionMarkDisconnectedWakesBlockedPollAndPublishesSnapshot() {
        val session = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        val epoch = session.queue.wakeEpoch()
        val result = AtomicReference<NotifiedValue?>()
        val started = CountDownLatch(1)
        val waiter = Thread {
            started.countDown()
            result.set(session.queue.poll(5000, epoch))
        }
        waiter.start()
        assertTrue("等待线程应启动", started.await(1, TimeUnit.SECONDS))
        Thread.sleep(50)
        val start = System.nanoTime()
        session.markDisconnected(4321L, 8)
        waiter.join(1000)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertFalse("markDisconnected 应唤醒阻塞 poll", waiter.isAlive)
        assertNull("空队列唤醒应返回 null", result.get())
        assertTrue("应在 <500ms 内返回，实际 ${elapsedMs}ms", elapsedMs < 500)
        // R152f（review 必修 3）：快照字段原子同时可见。
        val info = session.disconnect
        assertNotNull(info)
        assertEquals(4321L, info!!.atMs)
        assertEquals(8, info.status)
        assertEquals(4321L, session.disconnectedAtMs)
        assertEquals(8, session.disconnectStatus)
        assertFalse(session.active.get())
    }

    @Test
    fun gattNotifySessionMarkDisconnectedKeepsFirstTimestampAndLatestStatus() {
        val session = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        assertTrue(session.active.get())
        session.markDisconnected(1000L, 8)
        assertEquals(1000L, session.disconnectedAtMs)
        assertEquals(8, session.disconnectStatus)
        assertFalse(session.active.get())

        session.markDisconnected(2000L, 19)
        assertEquals("首次时间戳优先", 1000L, session.disconnectedAtMs)
        assertEquals("status 覆盖为最新", 19, session.disconnectStatus)

        session.markDisconnected(3000L, null)
        assertEquals("null status 不抹掉已有值", 19, session.disconnectStatus)
        assertEquals(1000L, session.disconnectedAtMs)
    }

    /* ------------------------ R152g（review 必修 1） ------------------------ */

    @Test
    fun gattTerminalCoversAliveDisconnectedAndStopCollect() {
        val alive = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        val t0 = gattTerminal(alive)
        assertFalse(t0.disconnected)
        assertNull(t0.info)

        alive.markDisconnected(1000L, 8)
        val t1 = gattTerminal(alive)
        assertTrue(t1.disconnected)
        assertNotNull(t1.info)
        assertEquals(1000L, t1.info!!.atMs)
        assertEquals(8, t1.info!!.status)

        // 仅 notify_stop 停收集（active.set(false)，无 DisconnectInfo 发布）：语义仍成立。
        val stopped = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        stopped.active.set(false)
        val t2 = gattTerminal(stopped)
        assertTrue(t2.disconnected)
        assertNull(t2.info)
    }

    @Test
    fun gattTerminalNeverReportsDisconnectedWithoutInfoOnMarkDisconnectedPath() {
        val session = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        // 确定性顺序变体：publish → active=false 完成后读取，info 必已可见。
        repeat(200) { i ->
            session.markDisconnected(1000L + i, i % 256)
            val t = gattTerminal(session)
            assertTrue(t.disconnected)
            assertNotNull("markDisconnected 路径下 disconnected=true 必须带 info", t.info)
            assertEquals(1000L, t.info!!.atMs)
        }

        // 并发尽力而为变体：写线程反复 markDisconnected，读线程循环 gattTerminal，
        // 断言永不出现 disconnected=true 且 info=null（先读 active=false 时 publish 必已发生）。
        // R152h（review 建议 1）：使用新建 session（active=true、info=null）——循环里已
        // markDisconnected 的 session 因 info 永不为空而证明力不足。首次发布只构成一个竞争
        // 窗口（writer 也可能在 reader 启动前就完成），因此这里是「有机会暴露」而非必然暴露。
        val concurrentSession = GattNotifySession(
            "AA:BB:CC:DD:EE:FF",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            fakeGatt(),
            null,
            null,
        )
        val violation = AtomicReference<String?>()
        val writer = Thread {
            repeat(200) { i -> concurrentSession.markDisconnected(3000L + i, i % 256) }
        }
        val reader = Thread {
            repeat(200) {
                val t = gattTerminal(concurrentSession)
                if (t.disconnected && t.info == null) {
                    violation.compareAndSet(null, "observed disconnected=true with info=null")
                }
            }
        }
        writer.start()
        reader.start()
        writer.join(2000)
        reader.join(2000)
        assertFalse("并发读线程应正常结束", reader.isAlive)
        assertFalse("并发写线程应正常结束", writer.isAlive)
        assertNull(violation.get())
    }

    /* -------------------------------- helpers ------------------------------- */

    private sealed interface ReadAction {
        class Data(val bytes: ByteArray) : ReadAction
        object Eof : ReadAction
        object Error : ReadAction
    }

    /** 假传输：按脚本吐出读结果；脚本耗尽时阻塞等待，直到 push 或 close（模拟 RFCOMM 阻塞读）。 */
    private class FakeSppTransport : SppTransport {
        private val lock = Object()
        private val actions = ArrayDeque<ReadAction>()
        @Volatile private var closedFlag = false
        /** R152f（review 必修）：首次进入 read 时 countDown，用于确定性验证读线程已启动。 */
        val readStarted = CountDownLatch(1)
        /** close() 被调用时 countDown。 */
        val closedLatch = CountDownLatch(1)
        private val readSignaled = java.util.concurrent.atomic.AtomicBoolean(false)

        fun push(action: ReadAction) {
            synchronized(lock) {
                actions.addLast(action)
                lock.notifyAll()
            }
        }

        override fun read(buf: ByteArray): Int {
            if (readSignaled.compareAndSet(false, true)) readStarted.countDown()
            synchronized(lock) {
                while (actions.isEmpty() && !closedFlag) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        return -1
                    }
                }
                if (actions.isEmpty()) return -1
                return when (val action = actions.removeFirst()) {
                    is ReadAction.Data -> {
                        val n = minOf(action.bytes.size, buf.size)
                        System.arraycopy(action.bytes, 0, buf, 0, n)
                        n
                    }
                    ReadAction.Eof -> -1
                    ReadAction.Error -> throw IOException("fake read error")
                }
            }
        }

        override fun write(bytes: ByteArray) = Unit

        override fun close() {
            synchronized(lock) {
                closedFlag = true
                lock.notifyAll()
            }
            closedLatch.countDown()
        }
    }

    private fun awaitTrue(timeoutMs: Long = 3000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        assertTrue("等待条件超时（${timeoutMs}ms）", cond())
    }

    /** 绕过 Android stub 构造器分配一个空壳 BluetoothGatt（仅持有引用，不调用其方法）。 */
    private fun fakeGatt(): BluetoothGatt {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, BluetoothGatt::class.java) as BluetoothGatt
    }
}
