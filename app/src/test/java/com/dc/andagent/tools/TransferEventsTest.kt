package com.dc.andagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransferEventsTest {

    @Test fun throttleAllowsFirstFrameStepsIntervalAndHundred() {
        val throttle = TransferProgressThrottle(percentStep = 5, intervalMs = 250L)
        assertTrue("首帧必须放行", throttle.allow("k", 0, 0L))
        assertFalse("同 percent 短时间内不重复", throttle.allow("k", 0, 10L))
        assertFalse("步进不足且间隔不足", throttle.allow("k", 4, 100L))
        assertTrue("percent 步进 >=5 放行", throttle.allow("k", 5, 100L))
        assertFalse("步进不足且间隔不足", throttle.allow("k", 9, 101L))
        assertTrue("间隔 >=250ms 放行", throttle.allow("k", 9, 350L))

        val hundred = TransferProgressThrottle()
        assertTrue(hundred.allow("p", 100, 0L))
        assertTrue("percent>=100 必放行", hundred.allow("p", 100, 1L))

        throttle.clear("k")
        assertTrue("clear 后重新首帧放行", throttle.allow("k", 9, 351L))
        throttle.clearAll()
        assertTrue("clearAll 后重新首帧放行", throttle.allow("k", 9, 352L))
    }

    @Test fun throttleConcurrentSmoke() {
        val throttle = TransferProgressThrottle()
        val threads = 4
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val errors = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { tid ->
                pool.execute {
                    try {
                        start.await()
                        for (i in 0..500) {
                            val key = "key-${tid % 2}"
                            throttle.allow(key, i % 101, i.toLong() * 10L)
                            if (i % 50 == 0) throttle.clear(key)
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("并发 allow 未在超时内完成", done.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals("并发 allow 不应抛异常", 0, errors.get())
    }

    @Test fun percentOfHandlesZeroNegativeBoundaryAndOverflow() {
        assertEquals(0, percentOf(0L, 0L))
        assertEquals(0, percentOf(5L, -10L))
        assertEquals(0, percentOf(-5L, 100L))
        assertEquals(0, percentOf(0L, 100L))
        assertEquals(50, percentOf(50L, 100L))
        assertEquals(100, percentOf(100L, 100L))
        assertEquals(100, percentOf(200L, 100L))
        assertEquals(33, percentOf(1L, 3L))
        assertEquals(100, percentOf(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test fun dispatcherPreservesSubmissionOrder() {
        val received = CopyOnWriteArrayList<Int>()
        val done = CountDownLatch(100)
        val dispatcher = TransferEventDispatcher({ e ->
            received.add(e.percent)
            done.countDown()
        })
        try {
            for (i in 0 until 100) {
                dispatcher.submit(
                    TransferProgressEvent("transfer.progress", "k", "a.bin", "send", i, i.toLong(), 100),
                )
            }
            assertTrue("100 条事件未在超时内送达", done.await(5, TimeUnit.SECONDS))
            assertEquals((0 until 100).toList(), received.toList())
        } finally {
            dispatcher.close()
        }
    }

    @Test fun dispatcherIsolatesSinkExceptionsAndDeliversLaterEvents() {
        val received = CopyOnWriteArrayList<Int>()
        val done = CountDownLatch(2)
        val dispatcher = TransferEventDispatcher({ e ->
            if (e.percent == 0) throw IllegalStateException("boom")
            received.add(e.percent)
            done.countDown()
        })
        try {
            for (i in 0 until 3) {
                dispatcher.submit(
                    TransferProgressEvent("transfer.progress", "k", "a.bin", "send", i, i.toLong(), 100),
                )
            }
            assertTrue("sink 抛异常后后续事件仍应送达", done.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(1, 2), received.toList())
        } finally {
            dispatcher.close()
        }
    }

    @Test fun dispatcherDoesNotDeliverAfterClose() {
        val received = CopyOnWriteArrayList<Int>()
        val first = CountDownLatch(1)
        val dispatcher = TransferEventDispatcher({ e ->
            received.add(e.percent)
            first.countDown()
        })
        try {
            dispatcher.submit(TransferProgressEvent("transfer.progress", "k", "a.bin", "send", 0, 0, 100))
            assertTrue(first.await(5, TimeUnit.SECONDS))
            dispatcher.close()
            dispatcher.submit(TransferProgressEvent("transfer.progress", "k", "a.bin", "send", 1, 1, 100))
            assertEquals(listOf(0), received.toList())
        } finally {
            dispatcher.close()
        }
    }

    @Test fun dispatcherDropsProgressBeforePendingOrDoneWhenFull() {
        val received = CopyOnWriteArrayList<TransferProgressEvent>()
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allDone = CountDownLatch(3)
        val dispatcher = TransferEventDispatcher({ e ->
            if (e.key == "blocker") {
                firstEntered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            received.add(e)
            allDone.countDown()
        }, capacity = 2)
        try {
            dispatcher.submit(TransferProgressEvent("transfer.progress", "blocker", "x", "send", 0, 0, 10))
            assertTrue("sink 应卡在首条事件", firstEntered.await(5, TimeUnit.SECONDS))
            dispatcher.submit(TransferProgressEvent("transfer.progress", "p1", "a", "send", 1, 1, 10))
            dispatcher.submit(TransferProgressEvent("transfer.pending", "pending1", "b", "receive"))
            dispatcher.submit(TransferProgressEvent("transfer.done", "done1", "c", "receive", ok = false))
            release.countDown()
            assertTrue("pending 与 done 必须最终送达", allDone.await(5, TimeUnit.SECONDS))
            val keys = received.map { it.key }
            assertFalse("最旧的 progress 应被挤掉", keys.contains("p1"))
            assertTrue(keys.contains("pending1"))
            assertTrue(keys.contains("done1"))
        } finally {
            release.countDown()
            dispatcher.close()
        }
    }

    @Test fun dispatcherDropsOldestDoneWhenNoProgressAvailable() {
        val received = CopyOnWriteArrayList<String>()
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allDone = CountDownLatch(3)
        val dispatcher = TransferEventDispatcher({ e ->
            if (e.key == "blocker") {
                firstEntered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            received.add(e.key)
            allDone.countDown()
        }, capacity = 2)
        try {
            dispatcher.submit(TransferProgressEvent("transfer.pending", "blocker", "x", "receive"))
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            dispatcher.submit(TransferProgressEvent("transfer.pending", "pending1", "a", "receive"))
            dispatcher.submit(TransferProgressEvent("transfer.done", "done1", "b", "receive", ok = false))
            dispatcher.submit(TransferProgressEvent("transfer.done", "done2", "c", "receive", ok = false))
            release.countDown()
            assertTrue(allDone.await(5, TimeUnit.SECONDS))
            assertFalse("最旧的 done 应被挤掉", received.contains("done1"))
            assertTrue(received.contains("pending1"))
            assertTrue(received.contains("done2"))
        } finally {
            release.countDown()
            dispatcher.close()
        }
    }

    @Test fun dispatcherDropsOldestWhenQueueIsAllPending() {
        val received = CopyOnWriteArrayList<String>()
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allDone = CountDownLatch(3)
        val dispatcher = TransferEventDispatcher({ e ->
            if (e.key == "blocker") {
                firstEntered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            received.add(e.key)
            allDone.countDown()
        }, capacity = 2)
        try {
            dispatcher.submit(TransferProgressEvent("transfer.pending", "blocker", "x", "receive"))
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            dispatcher.submit(TransferProgressEvent("transfer.pending", "p1", "a", "receive"))
            dispatcher.submit(TransferProgressEvent("transfer.pending", "p2", "b", "receive"))
            // 队列全 pending：兜底丢最旧，不得抛异常。
            dispatcher.submit(TransferProgressEvent("transfer.pending", "p3", "c", "receive"))
            release.countDown()
            assertTrue(allDone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("blocker", "p2", "p3"), received.toList())
        } finally {
            release.countDown()
            dispatcher.close()
        }
    }

    @Test fun sinkAttachEmitDetachAndListenerFailureIsolation() {
        TransferEventSink.resetForTest()
        try {
            val received = mutableListOf<TransferProgressEvent>()
            val first: (TransferProgressEvent) -> Unit = { received.add(it) }
            val other: (TransferProgressEvent) -> Unit = { received.add(it) }
            val event = TransferProgressEvent("transfer.progress", "k", "a.bin", "send", 10, 1, 10)

            TransferEventSink.attach(first)
            TransferEventSink.emit(event)
            assertEquals(1, received.size)

            // 引用不等不得摘除当前监听
            TransferEventSink.detach(other)
            TransferEventSink.emit(event)
            assertEquals(2, received.size)

            // 监听方抛异常绝不能外泄
            TransferEventSink.attach { throw IllegalStateException("boom") }
            TransferEventSink.emit(event)

            // detach 后不再收到
            TransferEventSink.resetForTest()
            val third: (TransferProgressEvent) -> Unit = { received.add(it) }
            TransferEventSink.attach(third)
            TransferEventSink.detach(third)
            TransferEventSink.emit(event)
            assertEquals(2, received.size)
        } finally {
            TransferEventSink.resetForTest()
        }
    }
}
