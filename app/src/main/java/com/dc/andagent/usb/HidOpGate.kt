package com.dc.andagent.usb

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R159：单 pending GATT 操作归属状态机（纯 JVM，无 Android 依赖）。
 *
 * 不变式：
 * 1. 同一时刻最多只有一个 pending 归属（[Handle]）。[begin] 在已有 pending（无论是否 abandoned）
 *    时返回 null，绝不覆盖旧 pending。
 * 2. 发起 API 返回 false（[notStarted]）表示底层不会再有回调，可安全清空 pending；
 *    等待超时（[abandon]）时底层 GATT 操作可能仍在进行、回调随时到达，必须保留 pending 归属并标记 abandoned。
 * 3. [complete] 只完成与 pending 目标完全匹配的操作并释放归属；目标不匹配或空闲时返回 false，不做任何修改。
 * 4. [wakeAll]（断连）清空 pending 并唤醒其 latch，之后可以重新建立 pending。
 */
class HidOpGate {
    enum class OpKind { CHAR_READ, DESC_READ, DESC_WRITE }

    data class Target(
        val kind: OpKind,
        val charUuid: UUID? = null,
        val charInstanceId: Int = -1,
        val descUuid: UUID? = null,
        val descCharInstanceId: Int = -1,
    )

    class Handle internal constructor(
        val target: Target,
        val latch: CountDownLatch = CountDownLatch(1),
    ) {
        @Volatile var status: Int = -1
            internal set

        @Volatile var value: ByteArray? = null
            internal set

        val isDone: Boolean get() = latch.count == 0L

        fun await(timeoutMs: Long): Boolean = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private val lock = Any()
    private var pending: Handle? = null
    private var abandoned = false

    val isIdle: Boolean get() = synchronized(lock) { pending == null }
    val hasPending: Boolean get() = synchronized(lock) { pending != null }
    val isAbandoned: Boolean get() = synchronized(lock) { pending != null && abandoned }

    /** 仅当没有未决操作时建立新归属；busy 返回 null，绝不覆盖旧 pending。 */
    fun begin(target: Target): Handle? = synchronized(lock) {
        if (pending != null) return null
        val h = Handle(target)
        pending = h
        abandoned = false
        h
    }

    /** 发起 API 返回 false：底层不会有回调，可安全清空 pending（仅当仍是该 handle）。 */
    fun notStarted(handle: Handle): Boolean = synchronized(lock) {
        if (pending !== handle) return false
        pending = null
        abandoned = false
        handle.latch.countDown()
        true
    }

    /** 等待超时：保留 pending 归属并标记 abandoned；迟到的回调只能完成该 handle。 */
    fun abandon(handle: Handle): Boolean = synchronized(lock) {
        if (pending !== handle) return false
        if (abandoned) return false
        abandoned = true
        true
    }

    fun complete(target: Target, status: Int, value: ByteArray? = null): Boolean = synchronized(lock) {
        val op = pending ?: return false
        if (op.target != target) return false
        op.status = status
        op.value = value?.copyOf()
        pending = null
        abandoned = false
        op.latch.countDown()
        true
    }

    fun complete(
        kind: OpKind,
        charUuid: UUID?,
        charInstanceId: Int,
        descUuid: UUID?,
        descCharInstanceId: Int,
        status: Int,
        value: ByteArray? = null,
    ): Boolean = complete(
        Target(kind, charUuid, charInstanceId, descUuid, descCharInstanceId),
        status,
        value,
    )

    /** 断连/收尾：清空 pending 并唤醒其 latch。 */
    fun wakeAll(): Boolean = synchronized(lock) {
        val op = pending
        pending = null
        abandoned = false
        op?.latch?.countDown()
        op != null
    }
}
