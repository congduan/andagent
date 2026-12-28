package com.dc.andagent.tools

import com.dc.andagent.usb.HidNotificationCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R159：HidNotificationCollector 纯 JVM 确定性单测。
 */
class HidNotificationCollectorTest {
    @Test
    fun offerBeforeStartAndBeyondMaxReportsIsRejected() {
        val c = HidNotificationCollector<Int>(3)
        assertFalse(c.isCollecting)
        assertFalse(c.offer(1))
        assertEquals(0, c.acceptedCount)

        assertTrue(c.start())
        assertTrue(c.offer(1))
        assertTrue(c.offer(2))
        assertTrue(c.offer(3))
        assertEquals(3, c.acceptedCount)
        assertTrue(c.reachedLimit)

        // 超过 maxReports 的不接收
        assertFalse(c.offer(4))
        assertEquals(3, c.acceptedCount)
        assertEquals(listOf(1, 2, 3), c.stopAndSnapshot())
    }

    @Test
    fun offerAfterStopIsIgnored() {
        val c = HidNotificationCollector<String>(5)
        c.start()
        assertTrue(c.offer("a"))
        assertTrue(c.offer("b"))

        val snapshot = c.stopAndSnapshot()
        assertEquals(listOf("a", "b"), snapshot)
        assertEquals(snapshot.size, c.acceptedCount)
        assertFalse(c.isCollecting)

        assertFalse(c.offer("c"))
        assertEquals(2, c.acceptedCount)
        assertEquals(listOf("a", "b"), c.stopAndSnapshot())
    }

    @Test
    fun stopAndSnapshotReturnsExactlyAcceptedItems() {
        val c = HidNotificationCollector<Int>(10)
        c.start()
        for (i in 1..4) assertTrue(c.offer(i))
        val snapshot = c.stopAndSnapshot()
        assertEquals(listOf(1, 2, 3, 4), snapshot)
        assertEquals(snapshot.size, c.acceptedCount)
        assertFalse(c.reachedLimit)
    }

    @Test
    fun stopAndSnapshotBeforeStartIsEmpty() {
        val c = HidNotificationCollector<Int>(4)
        assertTrue(c.stopAndSnapshot().isEmpty())
        assertEquals(0, c.acceptedCount)
        assertFalse(c.isCollecting)
    }

    @Test
    fun repeatedStartSemanticsAreExplicit() {
        val c = HidNotificationCollector<Int>(5)
        assertTrue(c.start())
        assertTrue(c.offer(1))

        // 已在收集时重复 start：空操作，保留当前条目
        assertFalse(c.start())
        assertTrue(c.isCollecting)
        assertEquals(1, c.acceptedCount)
        assertEquals(listOf(1), c.stopAndSnapshot())

        // stop 后再 start：清空上一窗口并重新收集
        assertTrue(c.start())
        assertEquals(0, c.acceptedCount)
        assertFalse(c.reachedLimit)
        assertTrue(c.offer(2))
        assertEquals(listOf(2), c.stopAndSnapshot())
    }

    @Test
    fun maxReportsOneAcceptsExactlyOne() {
        val c = HidNotificationCollector<Int>(1)
        c.start()
        assertTrue(c.offer(7))
        assertTrue(c.reachedLimit)
        assertFalse(c.offer(8))
        assertEquals(1, c.acceptedCount)
        assertEquals(listOf(7), c.stopAndSnapshot())
    }
}
