package com.dc.andagent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R81b-① review 必修①: ResolveGate 纯 JVM 单元测试。 */
class ResolveGateTest {

    @Test fun timeoutResidueBlocksNextResolveUntilFinished() {
        val gate = ResolveGate()
        val first = gate.tryBegin()
        assertNotNull(first)
        assertTrue(gate.isBusy())

        // 首项超时但未 finish：令牌仍在途
        assertFalse(gate.awaitIdle(20))
        assertNull(gate.tryBegin())

        gate.finish(first!!)
        assertFalse(gate.isBusy())
        assertTrue(gate.awaitIdle(20))
        val second = gate.tryBegin()
        assertNotNull(second)
        gate.finish(second!!)
        assertFalse(gate.isBusy())
    }

    @Test fun sharedGateSerializesTwoScans() {
        val gate = ResolveGate()
        // 第一轮扫描残留 resolve 未结束
        val scan1 = gate.tryBegin()!!
        // 第二轮扫描被挡住
        assertFalse(gate.awaitIdle(20))
        assertNull(gate.tryBegin())

        // 残留结束后第二轮恢复
        gate.finish(scan1)
        assertTrue(gate.awaitIdle(20))
        val scan2 = gate.tryBegin()
        assertNotNull(scan2)
        gate.finish(scan2!!)
    }

    @Test fun normalCompletionMakesGateImmediatelyIdle() {
        val gate = ResolveGate()
        val token = gate.tryBegin()!!
        assertTrue(gate.isBusy())
        gate.finish(token)
        assertFalse(gate.isBusy())
        assertTrue(gate.awaitIdle(0))
        assertNotNull(gate.tryBegin())
    }

    @Test fun finishIsIdempotentAndDoesNotClearNewerToken() {
        val gate = ResolveGate()
        val t1 = gate.tryBegin()!!
        gate.finish(t1)
        val t2 = gate.tryBegin()!!
        // 过期令牌重复 finish 不得误清新令牌
        gate.finish(t1)
        assertTrue(gate.isBusy())
        assertNull(gate.tryBegin())
        gate.finish(t2)
        assertFalse(gate.isBusy())
    }

    @Test fun awaitIdleWakesWhenInFlightTokenFinishes() {
        val gate = ResolveGate()
        val token = gate.tryBegin()!!
        val worker = Thread {
            Thread.sleep(50)
            gate.finish(token)
        }
        worker.start()
        assertTrue(gate.awaitIdle(2000))
        worker.join()
        assertFalse(gate.isBusy())
    }

    @Test fun awaitIdleInterruptedRestoresFlagAndKeepsBusy() {
        val gate = ResolveGate()
        val token = gate.tryBegin()!!
        assertTrue(gate.isBusy())
        Thread.currentThread().interrupt()
        try {
            assertFalse(gate.awaitIdle(2000))
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(gate.isBusy())
            assertNull(gate.tryBegin())
        } finally {
            Thread.interrupted() // 清除测试线程的中断标志
        }
        gate.finish(token)
        assertFalse(gate.isBusy())
        assertNotNull(gate.tryBegin())
    }

    @Test fun onResolutionStoppedPathReleasesGate() {
        val gate = ResolveGate()
        val token = gate.tryBegin()!!
        // 模拟超时：未收到终结回调，gate 仍 busy
        assertFalse(gate.awaitIdle(20))
        assertTrue(gate.isBusy())
        // 模拟 API 34 onResolutionStopped 回调到达：finish 释放令牌
        gate.finish(token)
        assertFalse(gate.isBusy())
        assertTrue(gate.awaitIdle(0))
        val next = gate.tryBegin()
        assertNotNull(next)
        gate.finish(next!!)
        assertFalse(gate.isBusy())
    }
}
