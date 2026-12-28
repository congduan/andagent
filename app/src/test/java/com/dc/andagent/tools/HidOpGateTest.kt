package com.dc.andagent.tools

import com.dc.andagent.usb.HidOpGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * R159：HidOpGate 单 pending 归属状态机确定性单测（显式顺序调用，无 sleep）。
 */
class HidOpGateTest {
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private fun descWriteTarget(instanceId: Int = 7): HidOpGate.Target =
        HidOpGate.Target(
            kind = HidOpGate.OpKind.DESC_WRITE,
            descUuid = cccd,
            descCharInstanceId = instanceId,
        )

    @Test
    fun abandonedOldCallbackCompletesOnlyOldHandle() {
        val gate = HidOpGate()
        val target = descWriteTarget()
        val old = gate.begin(target)!!

        // enable 写等待超时：保留 pending 归属并标记 abandoned
        assertTrue(gate.abandon(old))
        assertTrue(gate.isAbandoned)
        assertTrue(gate.hasPending)
        assertFalse(gate.isIdle)
        assertFalse(old.isDone)

        // abandoned 期间新操作被拒（不得覆盖 pending）
        assertNull(gate.begin(target))

        // 旧回调迟到：只完成旧 handle 并释放归属
        assertTrue(gate.complete(target, 0, byteArrayOf(0x01, 0x00)))
        assertEquals(0, old.status)
        assertTrue(old.value!!.contentEquals(byteArrayOf(0x01, 0x00)))
        assertTrue(old.isDone)
        assertTrue(gate.isIdle)
        assertFalse(gate.isAbandoned)

        // 之后建立的新 handle 是全新的、未被旧回调提前完成
        val fresh = gate.begin(target)!!
        assertNotSame(old, fresh)
        assertEquals(-1, fresh.status)
        assertNull(fresh.value)
        assertFalse(fresh.isDone)
        assertTrue(gate.hasPending)

        // 新 handle 只能由自己的回调完成，且不影响旧 handle
        assertTrue(gate.complete(target, 5, null))
        assertEquals(5, fresh.status)
        assertTrue(fresh.isDone)
        assertEquals(0, old.status)
        assertTrue(gate.isIdle)
    }

    @Test
    fun beginIsRejectedWhileAbandoned() {
        val gate = HidOpGate()
        val enable = descWriteTarget(7)
        val handle = gate.begin(enable)!!
        assertTrue(gate.abandon(handle))

        // 任何新操作（同目标或不同目标）在 abandoned 期间都被拒绝
        assertNull(gate.begin(enable))
        assertNull(gate.begin(descWriteTarget(8)))
        assertNull(
            gate.begin(
                HidOpGate.Target(
                    kind = HidOpGate.OpKind.DESC_READ,
                    descUuid = cccd,
                    descCharInstanceId = 7,
                ),
            ),
        )
        // 旧归属仍在，未被覆盖
        assertTrue(gate.isAbandoned)
        assertFalse(gate.isIdle)
        assertFalse(handle.isDone)

        // 旧回调消费后释放归属，才允许新操作
        assertTrue(gate.complete(enable, 0))
        assertTrue(gate.isIdle)
        val next = gate.begin(enable)
        assertTrue(next != null)
        assertFalse(next!!.isDone)
    }

    @Test
    fun cleanupDisableDoesNotReuseAbandonedEnablePending() {
        val gate = HidOpGate()
        val enableTarget = descWriteTarget(7)
        val enable = gate.begin(enableTarget)!!
        assertTrue(gate.abandon(enable))

        // finally 清理尝试写 disable：与旧 enable 同 kind / descriptor UUID / characteristic instanceId
        val disableTarget = descWriteTarget(7)
        val disable = gate.begin(disableTarget)
        // 复用被拒 → 调用方跳过该条 disable
        assertNull(disable)

        // 旧 enable 仍独占 pending，未被 disable 覆盖或提前完成
        assertTrue(gate.isAbandoned)
        assertFalse(enable.isDone)
        assertEquals(-1, enable.status)

        // 迟到的 enable 回调只完成旧 enable；随后才可建立新的 disable 归属
        assertTrue(gate.complete(enableTarget, 0))
        assertTrue(enable.isDone)
        assertTrue(gate.isIdle)
        val retryDisable = gate.begin(disableTarget)
        assertTrue(retryDisable != null)
        assertNotSame(enable, retryDisable)
    }

    @Test
    fun wakeAllClearsAbandonedPendingAndAllowsNewBegin() {
        val gate = HidOpGate()
        val target = descWriteTarget()
        val handle = gate.begin(target)!!
        assertTrue(gate.abandon(handle))
        assertFalse(handle.isDone)

        // 断连 wakeAll：清空 pending 并唤醒 latch
        assertTrue(gate.wakeAll())
        assertTrue(gate.isIdle)
        assertFalse(gate.isAbandoned)
        assertTrue(handle.isDone)
        assertTrue(handle.await(0))
        assertEquals(-1, handle.status)

        // wakeAll 之后新操作可正常发起与完成
        val fresh = gate.begin(target)!!
        assertNotSame(handle, fresh)
        assertFalse(fresh.isDone)
        assertTrue(gate.hasPending)
        assertTrue(gate.complete(target, 0))
        assertTrue(fresh.isDone)
        assertTrue(gate.isIdle)
    }

    @Test
    fun notStartedClearsOnlyOwnPending() {
        val gate = HidOpGate()
        val target = descWriteTarget()
        val h1 = gate.begin(target)!!
        assertTrue(gate.notStarted(h1))
        assertTrue(gate.isIdle)
        assertTrue(h1.isDone)

        val h2 = gate.begin(target)!!
        // 已不是当前归属的旧 handle：notStarted 不得清掉 h2
        assertFalse(gate.notStarted(h1))
        assertTrue(gate.hasPending)
        assertFalse(h2.isDone)
    }

    @Test
    fun completeWithMismatchedTargetLeavesPendingUntouched() {
        val gate = HidOpGate()
        val target = descWriteTarget(7)
        val handle = gate.begin(target)!!
        assertFalse(gate.complete(descWriteTarget(8), 0))
        assertFalse(gate.complete(target.copy(kind = HidOpGate.OpKind.DESC_READ), 0))
        assertTrue(gate.hasPending)
        assertFalse(handle.isDone)
        assertTrue(gate.complete(target, 0))
        assertTrue(gate.isIdle)
    }
}
