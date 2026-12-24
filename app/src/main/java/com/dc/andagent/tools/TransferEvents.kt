package com.dc.andagent.tools

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * R81b-③: 双机互传进度/待确认事件（发送与接收方向共用）。
 * 事件字段只含展示所需信息，绝不携带配对码、长期令牌、sha256 或原始请求头。
 */
data class TransferProgressEvent(
    val type: String,            // "transfer.pending" | "transfer.progress" | "transfer.done"
    val key: String,             // 行标识：接收=data id（TransferCodec.deterministicId 产物）；发送="send:<callId>:<idx>"
    val name: String,            // 文件名（已由上层清洗，勿再拼路径）
    val direction: String,       // "send" | "receive"
    val percent: Int = 0,        // 0..100
    val bytes: Long = 0L,
    val total: Long = 0L,
    val ok: Boolean? = null,     // 仅 transfer.done 有值
    val savedPath: String? = null, // 仅接收成功 done
    val from: String? = null,    // 仅接收：来源 IP（与 transfer_accept list 暴露的 from 同级信息）
    val reason: String? = null,  // 失败原因（TransferCodec 已知 reason 词表里的词，或 "rejected"/"size_mismatch"/"sha256_mismatch"）
    /** R81b-③: 接收侧随机不透明会话标签（仅用于待确认按钮校验会话归属；绝不等于 pairingCode/selfToken/sha256）。 */
    val session: String = "",
)

/** 进程级事件汇：接收侧由 TransferServer 默认 onEvent 发出，MainActivity 把桥监听挂在这里。 */
object TransferEventSink {
    @Volatile private var listener: ((TransferProgressEvent) -> Unit)? = null

    fun attach(l: (TransferProgressEvent) -> Unit) {
        listener = l
    }

    /** 引用相等才清，避免旧监听误摘新监听。 */
    fun detach(l: (TransferProgressEvent) -> Unit) {
        if (listener === l) listener = null
    }

    /** 监听方抛异常绝不能中断传输。 */
    fun emit(e: TransferProgressEvent) {
        runCatching { listener?.invoke(e) }
    }

    internal fun resetForTest() {
        listener = null
    }
}

/**
 * 有序异步派发：submit 非阻塞（可在持锁路径调用），单 daemon 线程严格按入队顺序调用 sink。
 * R81b-③ review 必修①：状态迁移与事件入队同临界区，派发顺序与状态变更顺序一致。
 */
class TransferEventDispatcher(
    private val sink: (TransferProgressEvent) -> Unit,
    private val capacity: Int = 256,
) : AutoCloseable {
    private val queue = LinkedBlockingQueue<TransferProgressEvent>(capacity)
    @Volatile private var closed = false
    private val lock = Any()
    private val submitLock = Any()
    private var thread: Thread? = null

    fun submit(event: TransferProgressEvent) {
        if (closed) return
        synchronized(submitLock) {
            if (!queue.offer(event)) {
                // 队列满：优先丢最旧 progress，其次最旧 done，全是 pending 才丢最旧事件。
                dropVictimLocked()
                queue.offer(event)
            }
        }
        if (closed) return
        ensureThread()
    }

    /** 仅在持 submitLock 时调用：有界、非阻塞、不等待消费线程。 */
    private fun dropVictimLocked() {
        val progressIt = queue.iterator()
        while (progressIt.hasNext()) {
            if (progressIt.next().type == "transfer.progress") {
                progressIt.remove()
                return
            }
        }
        val doneIt = queue.iterator()
        while (doneIt.hasNext()) {
            if (doneIt.next().type == "transfer.done") {
                doneIt.remove()
                return
            }
        }
        val anyIt = queue.iterator()
        if (anyIt.hasNext()) {
            anyIt.next()
            anyIt.remove()
        }
    }

    private fun ensureThread() {
        synchronized(lock) {
            if (closed) return
            if (thread?.isAlive != true) {
                thread = Thread({ loop() }, "andagent-transfer-events").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private fun loop() {
        while (true) {
            val e = try {
                queue.poll(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                if (closed) return
                continue
            }
            if (e == null) {
                if (closed && queue.isEmpty()) return
                continue
            }
            runCatching { sink(e) }
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            thread?.interrupt()
            thread = null
        }
        queue.clear()
    }
}

/**
 * per-key 进度节流：首帧、100%、百分比步进、时间间隔任一满足即放行。
 * allow 内部加锁——TransferServer 的 worker 线程会并发调用。
 */
class TransferProgressThrottle(
    private val percentStep: Int = 5,
    private val intervalMs: Long = 250L,
) {
    private data class Record(val percent: Int, val at: Long)

    private val records = HashMap<String, Record>()

    fun allow(key: String, percent: Int, nowMs: Long): Boolean = synchronized(this) {
        val p = percent.coerceIn(0, 100)
        val last = records[key]
        val ok = last == null ||
            p >= 100 ||
            p - last.percent >= percentStep ||
            nowMs - last.at >= intervalMs
        if (ok) records[key] = Record(p, nowMs)
        ok
    }

    fun clear(key: String) {
        synchronized(this) { records.remove(key) }
    }

    fun clearAll() {
        synchronized(this) { records.clear() }
    }
}

/** 字节进度百分比：total<=0 返回 0；用 Double 避免 bytes*100 溢出。 */
fun percentOf(bytes: Long, total: Long): Int {
    if (total <= 0L) return 0
    val clamped = bytes.coerceIn(0L, total)
    return ((clamped.toDouble() * 100.0) / total.toDouble()).toInt().coerceIn(0, 100)
}
