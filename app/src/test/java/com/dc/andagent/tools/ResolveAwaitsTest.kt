package com.dc.andagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

/** R81b-①: ResolveAwaits 纯 JVM 等待工具单元测试。 */
class ResolveAwaitsTest {

    @Test fun returnsDoneWhenLatchAlreadyCountedDown() {
        val latch = CountDownLatch(1)
        latch.countDown()
        assertEquals(ResolveAwaits.DONE, ResolveAwaits.await(latch, 1000))
    }

    @Test fun returnsTimeoutWhenNotCountedDown() {
        val latch = CountDownLatch(1)
        val start = System.nanoTime()
        assertEquals(ResolveAwaits.TIMEOUT, ResolveAwaits.await(latch, 20))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("应等待约 20ms，实际 ${elapsedMs}ms", elapsedMs >= 15)
    }

    @Test fun returnsInterruptedRestoresFlagAndLeavesLatchUsable() {
        val latch = CountDownLatch(1)
        Thread.currentThread().interrupt()
        try {
            assertEquals(ResolveAwaits.INTERRUPTED, ResolveAwaits.await(latch, 1000))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            assertTrue("中断标志应被恢复", Thread.interrupted()) // 读取并清除
        }
        assertFalse(Thread.currentThread().isInterrupted)
        assertEquals(1L, latch.count)
        val worker = Thread { latch.countDown() }
        worker.start()
        worker.join()
        assertEquals(0L, latch.count)
        assertEquals(ResolveAwaits.DONE, ResolveAwaits.await(latch, 1000))
    }
}
