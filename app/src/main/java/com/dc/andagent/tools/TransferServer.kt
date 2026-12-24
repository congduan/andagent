package com.dc.andagent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** R81a review 二轮必修①②: fixed stripe count for per-id .part writer serialization. */
private const val ID_LOCK_STRIPES = 64
/** R81a 三轮必修项⑤: 内部临时文件专用保留子目录，与最终文件目录分离。 */
private const val PARTS_SUBDIR = ".transfer-parts"

/**
 * Pure-JVM HTTP/1.1 receiver for R81a. No dependency on NanoHTTPD or Android APIs;
 * one accept thread plus a bounded daemon worker pool, streaming disk writes only.
 */
class TransferServer(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onHistory: (TransferHistoryRecord) -> Unit = {},
    /** 可注入的可用空间读数（测试用）；生产默认读取 [dir.usableSpace]。 */
    private val usableSpace: () -> Long = { dir.usableSpace },
    /** R81b-③: 进度/待确认事件出口；默认走进程级 [TransferEventSink]。 */
    private val onEvent: (TransferProgressEvent) -> Unit = { TransferEventSink.emit(it) },
    /** 仅测试用：stop() 释放 lifecycleLock 后、等待/清理前调用一次，用于构造并发重启场景。 */
    private val stopBarrier: (() -> Unit)? = null,
) : AutoCloseable {
    @Volatile var deviceName: String = "AndAgent"
    @Volatile var requireConfirm: Boolean = true
    @Volatile var maxFileBytes: Long = TransferCodec.DEFAULT_MAX_FILE_BYTES
    @Volatile var selfToken: String? = null
    @Volatile var pairingCode: String = ""
    /** R81b-③: 每次 start() 生成的随机不透明会话标签（16 位小写 hex），不参与任何凭据语义。 */
    @Volatile var sessionTag: String = ""
        private set

    /** R81a 收口轮必修②: 可注入的绝对期限（测试用短期限），默认取协议常量。 */
    internal var headerDeadlineMs: Long = TransferCodec.HEADER_DEADLINE_MS
    internal var jsonBodyDeadlineMs: Long = TransferCodec.JSON_BODY_DEADLINE_MS
    internal var dataBodyDeadlineMs: Long = TransferCodec.DATA_BODY_DEADLINE_MS

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var stopped: Boolean = false
    /** R81a 三轮必修项⑤⑥: 每次 start() 生成独立代际目录，旧实例线程无法命中新实例 .part。 */
    @Volatile private var generation: String = ""
    private val lifecycleLock = Any()
    private val stateLock = Any()
    /** R81a review 必修⑤: directory-level commit mutex for uniqueName + atomic rename. */
    private val commitLock = Any()
    private val authLock = Any()
    /** R81a review 必修②: every accepted socket is tracked so stop() can close blocked readers. */
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val states = LinkedHashMap<String, TransferState>()
    private val pendingByKey = LinkedHashMap<TransferCodec.FileKey, String>()
    private val rejectedKeys = LinkedHashMap<TransferCodec.FileKey, Long>()
    private val authFailures = LinkedHashMap<String, AuthFailure>()
    /**
     * R81a review 二轮必修①②: fixed, never-recycled stripe locks. Hash mapping is
     * constant per id, so the same id always shares one lock even across state
     * removal/re-prepare, and the table cannot grow with unknown ids.
     * Lock order: lockFor(id) -> stateLock -> commitLock (never acquire in reverse).
     */
    private val idLockStripes = Array(ID_LOCK_STRIPES) { Any() }
    private val receiveThrottle = TransferProgressThrottle()
    private var pool: ThreadPoolExecutor? = null
    private var acceptThread: Thread? = null

    /** 事件通道故障不得影响传输正确性；入队非阻塞，可在持锁路径调用。 */
    @Volatile private var events = TransferEventDispatcher(onEvent)

    private fun emitEvent(event: TransferProgressEvent) {
        events.submit(event)
    }

    private data class TransferState(
        val id: String,
        val key: TransferCodec.FileKey,
        val size: Long,
        val sha256: String?,
        val from: String,
        val createdAt: Long,
        var status: String, // pending | ready | rejected | done
        val resumeOffset: Long = 0L,
        /** R81a 三轮必修项④: 创建者来源 IP 与认证类别，状态只绑定同一主体。 */
        val ownerIp: String = from,
        val trusted: Boolean = false,
        /** R81b-③: 状态归属的会话标签，resolvePendingForSession 在同一 stateLock 内校验。 */
        val session: String,
    )

    private data class AuthFailure(var count: Int = 0, var lockedUntil: Long = 0L)

    /** R81a review 必修④: outcome of the single atomic prepare critical section. */
    private sealed interface PrepareOutcome {
        data class Ok(val id: String, val status: String, val resumeOffset: Long) : PrepareOutcome
        data object Rejected : PrepareOutcome
        data object PendingFull : PrepareOutcome
        data object Busy : PrepareOutcome
        data object Conflict : PrepareOutcome
        data object NoSpace : PrepareOutcome
    }

    /** R81a review 必修⑤: outcome of the commit-lock protected rename step. */
    private sealed interface CommitOutcome {
        data class Ok(val file: File) : CommitOutcome
        data class Err(val status: Int, val reason: String) : CommitOutcome
    }

    data class PendingTransfer(val id: String, val name: String, val size: Long, val from: String, val createdAt: Long)

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val input: InputStream,
    )

    val isRunning: Boolean get() = !stopped && serverSocket?.isClosed == false
    val boundPort: Int get() = serverSocket?.localPort ?: -1

    private fun lockFor(id: String): Any = idLockStripes[Math.floorMod(id.hashCode(), idLockStripes.size)]

    /** 仅测试用：断言分片锁表大小恒定为 64，不随未知 id 请求增长。 */
    internal fun lockTableSizeForTest(): Int = idLockStripes.size

    /** 仅测试用：当前代际保留子目录内的 .part 文件（或最终目录内的旧版遗留 .part）。 */
    internal fun partFileForTest(id: String): File = partFile(id, generation)

    /** 仅测试用：当前代际临时子目录。 */
    internal fun partsDirForTest(): File = partsDir(generation)

    fun start(port: Int = TransferCodec.DEFAULT_PORT): Int {
        require(port == 0 || port in TransferCodec.MIN_PORT..TransferCodec.MAX_PORT) {
            "端口必须在 ${TransferCodec.MIN_PORT}..${TransferCodec.MAX_PORT} 或为 0"
        }
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建接收目录：${dir.absolutePath}")
        synchronized(lifecycleLock) {
            check(!isRunning) { "监听已启动" }
            stopped = false
            generation = TransferCodec.hex(SecureRandom().generateSeed(8))
            // 独立随机会话标签，不复用 generation，避免暴露 .part 目录命名。
            sessionTag = TransferCodec.hex(SecureRandom().generateSeed(8))
            events = TransferEventDispatcher(onEvent)
            // 新会话从干净状态开始：即使旧 stop() 因代际变化跳过清理，也不复用旧会话状态。
            synchronized(stateLock) {
                states.clear()
                pendingByKey.clear()
                rejectedKeys.clear()
            }
            synchronized(authLock) { authFailures.clear() }
            val partsDir = partsDir(generation)
            if (!partsDir.exists() && !partsDir.mkdirs()) {
                throw IOException("无法创建临时目录：${partsDir.absolutePath}")
            }
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port), 50)
            serverSocket = socket
            val workers = ThreadPoolExecutor(
                // R81a review 必修②⑤: core=8 (with core timeout) so a blocked reader
                // cannot starve a queued second connection behind corePoolSize=0.
                8, 8, 30L, TimeUnit.SECONDS,
                ArrayBlockingQueue(8),
                object : ThreadFactory {
                    private val seq = AtomicInteger()
                    override fun newThread(r: Runnable): Thread = Thread(r, "andagent-transfer-w-${seq.incrementAndGet()}").apply {
                        isDaemon = true
                    }
                },
            )
            workers.allowCoreThreadTimeOut(true)
            pool = workers
            val thread = Thread({ acceptLoop(socket) }, "andagent-transfer-accept").apply { isDaemon = true }
            acceptThread = thread
            thread.start()
            return socket.localPort
        }
    }

    override fun close() = stop()

    fun stop() {
        val workers: ThreadPoolExecutor?
        val acceptor: Thread?
        val myGen: String
        val dispatcher: TransferEventDispatcher
        synchronized(lifecycleLock) {
            if (stopped) return
            stopped = true
            myGen = generation
            dispatcher = events
            runCatching { serverSocket?.close() }
            serverSocket = null
            // R81a review 必修②: close all accepted sockets so blocked reads wake up and
            // queued/in-flight handlers cannot keep writing .part files after stop().
            for (socket in activeSockets) runCatching { socket.close() }
            activeSockets.clear()
            workers = pool
            pool?.shutdownNow()
            pool = null
            acceptor = acceptThread
            acceptThread = null
            acceptor?.interrupt()
        }
        runCatching { stopBarrier?.invoke() }
        // R81b-③: bounded join on acceptor so the listening fd is deterministically closed
        // before stop() returns (NioSocketImpl close is async: accept() wakes and closes fd
        // after interrupt), preventing EADDRINUSE on immediate restart / post-stop connect.
        runCatching { acceptor?.join(1000) }
        // R81a review 必修②: await outside lifecycleLock (short timeout, no lock inversion).
        workers?.awaitTermination(2, TimeUnit.SECONDS)
        synchronized(stateLock) {
            // 仅清理本代际状态；期间若已 start() 新会话，绝不误清或清掉新会话状态。
            if (generation == myGen) {
                // .part files are intentionally retained for resume; in-memory state is cleared.
                states.clear()
                pendingByKey.clear()
                rejectedKeys.clear()
                // Rejection/confirmation records are session-only: after restart the receiver
                // must re-confirm (safety boundary), while .part bytes remain resumable.
                // Stripe locks are stateless and never cleared/recreated.
            }
        }
        synchronized(authLock) {
            if (generation == myGen) authFailures.clear()
        }
        // 只关闭捕获到的旧 dispatcher，绝不关闭新会话已替换的 events。
        dispatcher.close()
    }

    /** Pending transfers waiting for receiver confirmation. */
    fun pendingList(): List<PendingTransfer> = synchronized(stateLock) {
        states.values.filter { it.status == "pending" }.map {
            PendingTransfer(it.id, it.key.name, it.size, it.from, it.createdAt)
        }
    }

    /** 仅在持 stateLock 时调用：pending -> ready 并同临界区入队事件。 */
    private fun acceptLocked(id: String): Boolean {
        val st = states[id] ?: return false
        if (st.status != "pending") return false
        st.status = "ready"
        receiveThrottle.clear(id)
        emitEvent(
            TransferProgressEvent(
                type = "transfer.progress",
                key = id,
                name = st.key.name,
                direction = "receive",
                percent = percentOf(st.resumeOffset, st.size),
                bytes = st.resumeOffset,
                total = st.size,
                from = st.ownerIp,
                session = st.session,
            ),
        )
        return true
    }

    /** 仅在持 stateLock 时调用：pending -> rejected 并同临界区入队事件。 */
    private fun rejectLocked(id: String): Boolean {
        val st = states[id] ?: return false
        if (st.status != "pending") return false
        st.status = "rejected"
        rejectedKeys[st.key] = clock()
        receiveThrottle.clear(id)
        emitEvent(
            TransferProgressEvent(
                type = "transfer.done",
                key = id,
                name = st.key.name,
                direction = "receive",
                percent = percentOf(st.resumeOffset, st.size),
                bytes = st.resumeOffset,
                total = st.size,
                ok = false,
                from = st.ownerIp,
                reason = "rejected",
                session = st.session,
            ),
        )
        return true
    }

    fun accept(id: String): Boolean = synchronized(stateLock) { acceptLocked(id) }

    fun reject(id: String): Boolean = synchronized(stateLock) { rejectLocked(id) }

    /** R81b-③: 按会话标签校验的待确认操作；返回 "ok" | "stale" | "unknown_id"。 */
    fun resolvePendingForSession(id: String, session: String, accept: Boolean): String =
        synchronized(stateLock) {
            val tag = sessionTag
            if (tag.isEmpty() || session != tag) return@synchronized "stale"
            val st = states[id] ?: return@synchronized "unknown_id"
            if (st.session != session) return@synchronized "stale"
            val ok = if (accept) acceptLocked(id) else rejectLocked(id)
            if (ok) "ok" else "unknown_id"
        }

    private fun acceptLoop(socket: ServerSocket) {
        while (!stopped) {
            // 捕获本次运行的代际：即使 stop() 后又 start()，旧线程也只认旧代际目录。
            val gen = generation
            try {
                val client = socket.accept()
                try {
                    client.soTimeout = 30_000
                } catch (e: IOException) {
                    runCatching { client.close() }
                    continue
                }
                val workers = pool
                if (workers == null || workers.isShutdown || stopped) {
                    runCatching { client.close() }
                    break
                }
                activeSockets.add(client)
                try {
                    workers.execute { handleConnection(client, gen) }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    activeSockets.remove(client)
                    runCatching { respond(client, 503, TransferCodec.jsonError(503, "queue_full").second) }
                    runCatching { client.close() }
                }
            } catch (e: java.net.SocketException) {
                if (stopped) break
                System.err.println("[andagent-transfer] accept socket error: ${e.javaClass.simpleName}")
            } catch (e: Throwable) {
                if (stopped) break
                // The accept loop must never die because of one bad connection.
                System.err.println("[andagent-transfer] accept loop recovered: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun handleConnection(socket: Socket, gen: String) {
        if (!isCurrentGen(gen)) {
            runCatching { socket.close() }
            return
        }
        activeSockets.add(socket)
        try {
            socket.use { s ->
                // R81a review 必修⑨: catch inside socket.use so a valid 500 JSON can be
                // written before the socket is closed.
                try {
                    if (!isCurrentGen(gen)) return@use
                    val input = BufferedInputStream(s.getInputStream(), TransferCodec.COPY_BUFFER_BYTES)
                    when (val parsed = readHead(s, input)) {
                        HeadResult.TooLarge, HeadResult.Eof -> {
                            respond(s, 400, TransferCodec.jsonError(400, "bad_request").second)
                        }
                        HeadResult.Timeout -> {
                            respond(s, 408, TransferCodec.jsonError(408, "request_timeout").second)
                        }
                        is HeadResult.Ok -> dispatch(s, parsed.req, gen)
                    }
                } catch (e: Throwable) {
                    // Never leak stack traces or secrets to the remote peer.
                    if (!stopped) {
                        System.err.println("[andagent-transfer] connection error: ${e.javaClass.simpleName}")
                        runCatching { respond(s, 500, TransferCodec.jsonError(500, "server_error").second) }
                    }
                }
            }
        } catch (e: Throwable) {
            if (!stopped) System.err.println("[andagent-transfer] socket error: ${e.javaClass.simpleName}")
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private sealed interface HeadResult {
        object TooLarge : HeadResult
        object Eof : HeadResult
        object Timeout : HeadResult
        class Ok(val req: Request) : HeadResult
    }

    private fun readHead(socket: Socket, input: BufferedInputStream): HeadResult {
        val bytes = ByteArrayOutputStream(512)
        var newlines = 0
        val deadlineNanos = System.nanoTime() + headerDeadlineMs.coerceAtLeast(1L) * 1_000_000L
        while (true) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return HeadResult.Timeout
            runCatching {
                socket.soTimeout = minOf(remainingMs, Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            }
            val b = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return HeadResult.Timeout
            }
            if (b < 0) return HeadResult.Eof
            bytes.write(b)
            if (bytes.size() > TransferCodec.MAX_HEAD_BYTES) return HeadResult.TooLarge
            if (b == '\n'.code) {
                newlines++
                if (newlines > TransferCodec.MAX_HEAD_LINES) return HeadResult.TooLarge
                val raw = bytes.toByteArray()
                if (raw.size >= 4 &&
                    raw[raw.size - 4].toInt() == '\r'.code &&
                    raw[raw.size - 3].toInt() == '\n'.code &&
                    raw[raw.size - 2].toInt() == '\r'.code &&
                    raw[raw.size - 1].toInt() == '\n'.code
                ) {
                    break
                }
            }
        }
        val lines = String(bytes.toByteArray(), Charsets.ISO_8859_1).split("\r\n")
        val requestLine = lines.firstOrNull()?.trim() ?: return HeadResult.TooLarge
        val parts = requestLine.split(' ')
        if (parts.size < 2) return HeadResult.TooLarge
        val method = parts[0].uppercase()
        val target = parts[1]
        val qIndex = target.indexOf('?')
        val path = if (qIndex < 0) target else target.substring(0, qIndex)
        val query = linkedMapOf<String, String>()
        if (qIndex >= 0) {
            for (pair in target.substring(qIndex + 1).split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq < 0) query[pair] = ""
                else query[pair.substring(0, eq)] = pair.substring(eq + 1)
            }
        }
        val headers = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
        }
        return HeadResult.Ok(Request(method, path, query, headers, input))
    }

    private fun dispatch(socket: Socket, req: Request, gen: String) {
        // R81a review 必修②: no response after stop(); close immediately.
        if (!isCurrentGen(gen)) {
            runCatching { socket.close() }
            return
        }
        val known = when (req.path) {
            "/v1/ping" -> "GET"
            "/v1/prepare", "/v1/data", "/v1/complete" -> "POST"
            "/v1/status" -> "GET"
            else -> null
        }
        if (known == null) {
            respond(socket, 404, TransferCodec.jsonError(404, "not_found").second)
            return
        }
        if (req.method != known) {
            respond(socket, 405, TransferCodec.jsonError(405, "method_not_allowed").second)
            return
        }
        if (req.path == "/v1/ping") {
            respond(socket, 200, buildJsonObject {
                put("ok", true)
                put("proto", TransferCodec.PROTO)
                put("name", deviceName)
                put("requireConfirm", requireConfirm)
            }.toString())
            return
        }
        val ip = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "unknown"
        val authHeader = req.headers[TransferCodec.AUTH_HEADER]
        val auth = authenticate(authHeader, ip)
        if (!auth.ok) {
            val err = if (auth.locked) {
                TransferCodec.jsonError(429, "too_many_attempts", mapOf("retryAfterMs" to auth.retryAfterMs))
            } else {
                TransferCodec.jsonError(401, "bad_auth")
            }
            respond(socket, err.first, err.second)
            return
        }
        when (req.path) {
            "/v1/prepare" -> handlePrepare(socket, req, auth.trusted, ip, gen)
            "/v1/status" -> handleStatus(socket, req, ip, auth.trusted, gen)
            "/v1/data" -> handleData(socket, req, ip, auth.trusted, gen)
            "/v1/complete" -> handleComplete(socket, req, ip, auth.trusted, gen)
        }
    }

    private data class AuthResult(val ok: Boolean, val trusted: Boolean = false, val locked: Boolean = false, val retryAfterMs: Long = 0L)

    private fun authenticate(header: String?, ip: String): AuthResult {
        val now = clock()
        synchronized(authLock) {
            val failure = authFailures[ip]
            if (failure != null && failure.lockedUntil > now) {
                return AuthResult(false, locked = true, retryAfterMs = failure.lockedUntil - now)
            }
            val ok = when {
                header == null -> false
                header.startsWith("code:", ignoreCase = true) ->
                    TransferCodec.verifyPairingCode(header.substring(5), pairingCode)
                header.startsWith("token:", ignoreCase = true) -> {
                    val expected = selfToken
                    expected != null && TransferCodec.verifyToken(header.substring(6), expected)
                }
                else -> false
            }
            if (ok) {
                authFailures.remove(ip)
                return AuthResult(true, trusted = header!!.startsWith("token:", ignoreCase = true))
            }
            // Reset only when a previous lock has expired, not while counting ordinary failures.
            val fresh = if (failure != null && failure.lockedUntil > 0L && failure.lockedUntil <= now) {
                AuthFailure()
            } else (failure ?: AuthFailure())
            fresh.count++
            if (fresh.count >= TransferCodec.AUTH_FAIL_LIMIT) {
                fresh.lockedUntil = now + TransferCodec.AUTH_LOCK_MS
            }
            authFailures[ip] = fresh
            return AuthResult(false)
        }
    }

    private fun contentLength(req: Request): Long? =
        req.headers["Content-Length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0 }

    private sealed interface BodyResult {
        class Ok(val body: String) : BodyResult
        object Bad : BodyResult
        object Timeout : BodyResult
    }

    private fun readBody(socket: Socket, req: Request, max: Int): BodyResult {
        val len = contentLength(req) ?: return BodyResult.Bad
        if (len > max) return BodyResult.Bad
        val buffer = ByteArray(len.toInt())
        var offset = 0
        val deadlineNanos = System.nanoTime() + jsonBodyDeadlineMs.coerceAtLeast(1L) * 1_000_000L
        while (offset < buffer.size) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return BodyResult.Timeout
            runCatching {
                socket.soTimeout = minOf(remainingMs, Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            }
            val n = try {
                req.input.read(buffer, offset, buffer.size - offset)
            } catch (_: SocketTimeoutException) {
                return BodyResult.Timeout
            }
            if (n <= 0) return BodyResult.Bad
            offset += n
        }
        return BodyResult.Ok(String(buffer, Charsets.UTF_8))
    }

    private fun partsRoot(): File = File(dir, PARTS_SUBDIR)
    private fun partsDir(gen: String): File = File(partsRoot(), gen)
    private fun partFile(id: String, gen: String): File = File(partsDir(gen), "$id.part")
    private fun partLength(id: String, gen: String): Long = partFile(id, gen).let { if (it.isFile) it.length() else 0L }
    private fun isCurrentGen(gen: String): Boolean = !stopped && generation == gen

    /**
     * R81a 三轮必修项⑤⑥: 把旧代际（或旧版最终目录内）的 `.part` 迁入当前代际目录，
     * 使续传保留的同时，旧实例线程的删除动作只触及旧代际目录、绝不会命中新实例文件。
     * 调用方须持有 stateLock（prepare 路径）。
     */
    private fun adoptPart(id: String, gen: String): Long {
        val target = partFile(id, gen)
        if (target.isFile) return target.length()
        val candidates = mutableListOf<File>()
        candidates += File(dir, ".$id.part")
        partsRoot().listFiles()?.filter { it.isDirectory && it.name != gen }?.forEach { old ->
            candidates += File(old, "$id.part")
        }
        for (src in candidates) {
            if (!src.isFile || !isCurrentGen(gen)) continue
            val parent = partsDir(gen)
            if (!parent.exists() && !parent.mkdirs()) continue
            val moved = src.renameTo(target) || runCatching {
                src.copyTo(target, overwrite = true)
                src.delete()
            }.getOrDefault(false)
            if (moved && target.isFile) return target.length()
        }
        return 0L
    }

    /** R81a 三轮必修项⑦: 在 stateLock 内统计所有在飞状态剩余字节，统一做空间预留校验。 */
    private fun canReserveSpace(need: Long, excludeId: String?, gen: String): Boolean {
        val inflight = states.values
            .filter { (it.status == "pending" || it.status == "ready") && it.id != excludeId }
            .sumOf { st -> (st.size - partLength(st.id, gen)).coerceAtLeast(0L) }
        return usableSpace() >= need + inflight + TransferCodec.RESERVE_SPACE_BYTES
    }

    private fun clearPartAndState(
        id: String,
        gen: String,
        state: TransferState,
        terminalEvent: TransferProgressEvent? = null,
    ) {
        if (isCurrentGen(gen)) runCatching { partFile(id, gen).delete() }
        synchronized(stateLock) {
            if (states[id] === state && state.session == sessionTag) {
                // 入队与状态删除同临界区，保证事件顺序与状态迁移一致。
                if (terminalEvent != null) emitEvent(terminalEvent)
                states.remove(id)
                pendingByKey.remove(state.key)
            }
        }
    }

    /** 仅在持 stateLock 时调用：按当前状态只对 pending/ready 入队事件。 */
    private fun enqueuePrepareEvent(state: TransferState, resumeOffset: Long) {
        val type = when (state.status) {
            "pending" -> "transfer.pending"
            "ready" -> "transfer.progress"
            else -> return
        }
        emitEvent(
            TransferProgressEvent(
                type = type,
                key = state.id,
                name = state.key.name,
                direction = "receive",
                percent = percentOf(resumeOffset, state.size),
                bytes = resumeOffset,
                total = state.size,
                from = state.ownerIp,
                session = state.session,
            ),
        )
    }

    private fun handlePrepare(socket: Socket, req: Request, trusted: Boolean, ip: String, gen: String) {
        val obj = when (val body = readBody(socket, req, TransferCodec.MAX_PREPARE_BODY_BYTES)) {
            BodyResult.Timeout -> {
                respondError(socket, 408, "request_timeout")
                return
            }
            BodyResult.Bad -> {
                respondError(socket, 400, "bad_request")
                return
            }
            is BodyResult.Ok -> TransferCodec.parseJsonObject(body.body)
        }
        val rawName = TransferCodec.stringField(obj, "name")
        val size = TransferCodec.longField(obj, "size")
        val sha = TransferCodec.stringField(obj, "sha256")
        if (rawName == null || size == null || size < 0 ||
            (sha != null && !TransferCodec.isHexSha256(sha))
        ) {
            respondError(socket, 400, if (sha != null && !TransferCodec.isHexSha256(sha)) "bad_sha256" else "bad_request")
            return
        }
        val safeName = TransferCodec.sanitizeFileName(rawName)
        if (size > maxFileBytes) {
            respondError(socket, 413, "too_large", mapOf("maxBytes" to maxFileBytes))
            return
        }
        val key = TransferCodec.fileKey(safeName, size, sha)
        val now = clock()
        // R81a review 必修④ + ⑧: reject check, TTL cleanup, lookup, subject binding,
        // capacity/space check and state creation/resume all happen in ONE stateLock critical section.
        val outcome: PrepareOutcome = synchronized(stateLock) {
            if (!isCurrentGen(gen)) {
                PrepareOutcome.Conflict
            } else {
                // (a) prune expired rejected keys and their rejected states
                val expired = rejectedKeys.filter { now - it.value > TransferCodec.REJECT_TTL_MS }.map { it.key }
                for (k in expired) {
                    rejectedKeys.remove(k)
                    val rid = pendingByKey.remove(k)
                    if (rid != null && states[rid]?.status == "rejected") states.remove(rid)
                }
                val rejectedAt = rejectedKeys[key]
                if (rejectedAt != null && now - rejectedAt <= TransferCodec.REJECT_TTL_MS) {
                    PrepareOutcome.Rejected
                } else {
                    if (rejectedAt != null) {
                        rejectedKeys.remove(key)
                        val rid = pendingByKey.remove(key)
                        if (rid != null && states[rid]?.status == "rejected") states.remove(rid)
                    }
                    val existingId = pendingByKey[key]
                    val existing = existingId?.let { states[it] }
                    if (existing != null && (existing.status == "pending" || existing.status == "ready")) {
                        // R81a 三轮必修项④: 只绑定同一来源主体；他人/他种认证类别不得续传或升权。
                        if (existing.ownerIp != ip || existing.trusted != trusted) {
                            PrepareOutcome.Conflict
                        } else {
                            if (trusted && existing.status == "pending") existing.status = "ready"
                            // ③ report the retained .part length for immediate resume; delete corrupt oversized part.
                            var partLen = adoptPart(existing.id, gen)
                            val part = partFile(existing.id, gen)
                            if (partLen > existing.size) {
                                if (isCurrentGen(gen)) runCatching { part.delete() }
                                partLen = 0L
                            }
                            val need = (existing.size - partLen).coerceAtLeast(0L)
                            if (!canReserveSpace(need, existing.id, gen)) {
                                PrepareOutcome.NoSpace
                            } else {
                                enqueuePrepareEvent(existing, partLen)
                                PrepareOutcome.Ok(existing.id, existing.status, partLen)
                            }
                        }
                    } else {
                        val needsConfirm = !trusted && requireConfirm
                        if (needsConfirm && states.values.count { it.status == "pending" } >= TransferCodec.MAX_PENDING) {
                            PrepareOutcome.PendingFull
                        } else {
                            // (b) total state cap (pending + ready + done): evict oldest done trail first.
                            if (states.size >= TransferCodec.MAX_STATES) {
                                while (states.size >= TransferCodec.MAX_STATES) {
                                    val oldestDone = states.entries.firstOrNull { it.value.status == "done" } ?: break
                                    states.remove(oldestDone.key)
                                }
                            }
                            if (states.size >= TransferCodec.MAX_STATES) {
                                PrepareOutcome.Busy
                            } else {
                                // ③ deterministic id derived from the key: .part survives stop/start
                                // via adoption into the current generation's reserved subdirectory.
                                val id = TransferCodec.deterministicId(key)
                                var partLen = adoptPart(id, gen)
                                if (partLen > size) {
                                    // Corrupt oversized part: delete and start over.
                                    if (isCurrentGen(gen)) runCatching { partFile(id, gen).delete() }
                                    partLen = 0L
                                }
                                val resumeOffset = partLen.coerceAtMost(size)
                                val need = (size - resumeOffset).coerceAtLeast(0L)
                                // R81a 三轮必修项⑦: 本次剩余需求 + 在飞合计剩余 + RESERVE 统一校验。
                                if (!canReserveSpace(need, null, gen)) {
                                    PrepareOutcome.NoSpace
                                } else {
                                    val status = if (needsConfirm) "pending" else "ready"
                                    val newState = TransferState(
                                        id, key, size, sha, ip, now, status, resumeOffset,
                                        ownerIp = ip, trusted = trusted, session = sessionTag,
                                    )
                                    states[id] = newState
                                    pendingByKey[key] = id
                                    enqueuePrepareEvent(newState, resumeOffset)
                                    PrepareOutcome.Ok(id, status, resumeOffset)
                                }
                            }
                        }
                    }
                }
            }
        }
        when (outcome) {
            PrepareOutcome.Rejected -> {
                respondError(socket, 403, "rejected")
                return
            }
            PrepareOutcome.PendingFull -> {
                respondError(socket, 503, "pending_full")
                return
            }
            PrepareOutcome.Busy -> {
                respondError(socket, 503, "busy")
                return
            }
            PrepareOutcome.Conflict -> {
                respondError(socket, 409, "conflict")
                return
            }
            PrepareOutcome.NoSpace -> {
                respondError(socket, 507, "no_space")
                return
            }
            is PrepareOutcome.Ok -> {
                respond(socket, 200, buildJsonObject {
                    put("ok", true)
                    put("id", outcome.id)
                    put("status", outcome.status)
                    put("resumeOffset", outcome.resumeOffset)
                    put("name", safeName)
                    put("maxBytes", maxFileBytes)
                }.toString())
            }
        }
    }

    private fun handleStatus(socket: Socket, req: Request, ip: String, trusted: Boolean, gen: String) {
        val id = req.query["id"]
        if (id.isNullOrBlank()) {
            respondError(socket, 404, "unknown_id")
            return
        }
        // R81a review 二轮必修①②: stripe lock first (lockFor -> stateLock), then read part length.
        synchronized(lockFor(id)) {
            val state = synchronized(stateLock) { states[id] }
            if (state == null) {
                respond(socket, 200, buildJsonObject {
                    put("ok", true)
                    put("status", "unknown")
                    put("resumeOffset", 0L)
                    put("receivedBytes", 0L)
                }.toString())
                return@synchronized
            }
            // R81a 三轮必修项④: 查询也不得跨主体泄露传输进度。
            if (state.ownerIp != ip || state.trusted != trusted) {
                respondError(socket, 403, "forbidden")
                return@synchronized
            }
            val offset = partLength(id, gen)
            respond(socket, 200, buildJsonObject {
                put("ok", true)
                put("status", state.status)
                put("resumeOffset", offset)
                put("receivedBytes", offset)
            }.toString())
        }
    }

    private fun handleData(socket: Socket, req: Request, ip: String, trusted: Boolean, gen: String) {
        val len = contentLength(req)
        if (len == null) {
            respondError(socket, 411, "length_required")
            return
        }
        val id = req.query["id"]
        val offset = req.query["offset"]?.toLongOrNull()
        if (id == null || offset == null || offset < 0 || !isCurrentGen(gen)) {
            respondError(socket, 404, "unknown_id")
            return
        }
        synchronized(lockFor(id)) {
            // R81a review 必修⑤ + 二轮必修②: re-fetch current state under stateLock while holding stripe lock;
            // never reuse a stale object captured before entering the lock.
            val state = synchronized(stateLock) { states[id] }
            if (state == null || state.status == "done" || !isCurrentGen(gen)) {
                respondError(socket, 404, "unknown_id")
                return@synchronized
            }
            if (state.ownerIp != ip || state.trusted != trusted) {
                respondError(socket, 403, "forbidden")
                return@synchronized
            }
            if (state.status != "ready") {
                respondError(
                    socket, 409,
                    when (state.status) {
                        "pending" -> "not_ready"
                        "rejected" -> "rejected"
                        else -> "unknown_id"
                    },
                )
                return@synchronized
            }
            val part = partFile(id, gen)
            val current = if (part.isFile) part.length() else 0L
            if (offset != current) {
                respondError(socket, 409, "offset_mismatch", mapOf("expected" to current))
                return@synchronized
            }
            if (len > state.size - current || current + len > maxFileBytes) {
                respondError(socket, 413, "too_large", mapOf("maxBytes" to maxFileBytes))
                return@synchronized
            }
            val dirForGen = partsDir(gen)
            if (!dirForGen.exists() && !dirForGen.mkdirs()) {
                respondError(socket, 500, "server_error")
                return@synchronized
            }
            val buffer = ByteArray(TransferCodec.COPY_BUFFER_BYTES)
            var remaining: Long = len
            var noSpace = false
            var timedOut = false
            val deadlineNanos = System.nanoTime() + dataBodyDeadlineMs.coerceAtLeast(1L) * 1_000_000L
            try {
                FileOutputStream(part, true).use { out ->
                    while (remaining > 0) {
                        // R81a review 必修②⑤ + 三轮必修项⑥: stop()/代际变化必须中止写入。
                        if (!isCurrentGen(gen)) return@synchronized
                        // R81a 收口轮必修②: 绝对总期限到点即停，心跳/进度不续期。
                        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                        if (remainingMs <= 0L) {
                            timedOut = true
                            break
                        }
                        runCatching {
                            socket.soTimeout = minOf(30_000L, remainingMs).coerceAtLeast(1L).toInt()
                        }
                        val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                        // R81a 三轮必修项⑦: 每块写之前校验剩余空间，不足则删除本次 part 状态并返回 507。
                        if (usableSpace() < toRead.toLong() + TransferCodec.RESERVE_SPACE_BYTES) {
                            noSpace = true
                            break
                        }
                        val n = try {
                            req.input.read(buffer, 0, toRead)
                        } catch (_: SocketTimeoutException) {
                            timedOut = true
                            break
                        }
                        if (n <= 0) break
                        out.write(buffer, 0, n)
                        remaining -= n
                        // R81b-③: current 是本段起点字节数，len - remaining 为本段已写字节数。
                        val bytes = current + (len - remaining)
                        val percent = percentOf(bytes, state.size)
                        if (isCurrentGen(gen) && receiveThrottle.allow(id, percent, clock())) {
                            emitEvent(
                                TransferProgressEvent(
                                    type = "transfer.progress",
                                    key = id,
                                    name = state.key.name,
                                    direction = "receive",
                                    percent = percent,
                                    bytes = bytes,
                                    total = state.size,
                                    from = state.from,
                                    session = state.session,
                                ),
                            )
                        }
                    }
                    out.flush()
                }
            } catch (e: IOException) {
                // R81a review 二轮建议项: 异常中断与 EOF 截回不同——IOException 时保留本段
                // 已写入的字节，客户端用 prepare/resumeOffset 从 .part 现状续传；只有普通
                // EOF（remaining > 0）才把 .part 截回段起点，避免半帧被当作已写数据。
                if (isCurrentGen(gen)) respondError(socket, 500, "server_error")
                return@synchronized
            }
            if (noSpace) {
                val bytes = current + (len - remaining)
                clearPartAndState(
                    id, gen, state,
                    TransferProgressEvent(
                        type = "transfer.done",
                        key = id,
                        name = state.key.name,
                        direction = "receive",
                        percent = percentOf(bytes, state.size),
                        bytes = bytes,
                        total = state.size,
                        ok = false,
                        from = state.from,
                        reason = "no_space",
                        session = state.session,
                    ),
                )
                receiveThrottle.clear(id)
                respondError(socket, 507, "no_space")
                return@synchronized
            }
            if (timedOut || remaining > 0) {
                // R81a review 必修⑥ + 收口轮必修②: truncate incomplete/timed-out tail so the
                // client can resume from the retained .part via prepare/resumeOffset.
                if (isCurrentGen(gen)) {
                    runCatching {
                        val raf = java.io.RandomAccessFile(part, "rw")
                        raf.use { it.setLength(current) }
                    }
                }
                if (timedOut) respondError(socket, 408, "request_timeout")
                else respondError(socket, 400, "bad_request")
                return@synchronized
            }
            val stillReady = synchronized(stateLock) { states[id]?.status == "ready" }
            if (!stillReady || !isCurrentGen(gen)) {
                if (isCurrentGen(gen)) runCatching { part.delete() }
                return@synchronized
            }
            respond(socket, 200, buildJsonObject {
                put("ok", true)
                put("received", part.length())
            }.toString())
        }
    }

    private fun handleComplete(socket: Socket, req: Request, ip: String, trusted: Boolean, gen: String) {
        val id = req.query["id"]
        if (id == null || !isCurrentGen(gen)) {
            respondError(socket, 404, "unknown_id")
            return
        }
        // R81a review 二轮必修①②: fixed stripe lock survives state removal/re-prepare,
        // so no lock is ever recycled for the same id (M2 race structurally eliminated).
        synchronized(lockFor(id)) {
            // Re-fetch current state under stateLock while holding stripe lock.
            val state = synchronized(stateLock) { states[id] }
            if (state == null || state.status == "done" || !isCurrentGen(gen)) {
                respondError(socket, 404, "unknown_id")
                return@synchronized
            }
            if (state.ownerIp != ip || state.trusted != trusted) {
                respondError(socket, 403, "forbidden")
                return@synchronized
            }
            if (state.status == "pending") {
                respondError(socket, 409, "not_ready")
                return@synchronized
            }
            if (state.status == "rejected") {
                respondError(socket, 409, "rejected")
                return@synchronized
            }
            val part = partFile(id, gen)
            // R81a 三轮必修项⑤: 临时文件必须确为当前代际保留子目录内的普通文件。
            val partIsValid = part.isFile &&
                runCatching { part.canonicalFile.parentFile == partsDir(gen).canonicalFile }.getOrDefault(false)
            val actual = if (partIsValid) part.length() else 0L
            // R81a review 必修⑥: any length mismatch (short or long) deletes the corrupt
            // part, clears the state and writes no history.
            if (!partIsValid || actual != state.size) {
                clearPartAndState(
                    id, gen, state,
                    TransferProgressEvent(
                        type = "transfer.done",
                        key = id,
                        name = state.key.name,
                        direction = "receive",
                        percent = percentOf(actual, state.size),
                        bytes = actual,
                        total = state.size,
                        ok = false,
                        from = state.from,
                        reason = "size_mismatch",
                        session = state.session,
                    ),
                )
                receiveThrottle.clear(id)
                respondError(socket, 422, "size_mismatch", mapOf("expected" to state.size, "actual" to actual))
                return@synchronized
            }
            val expectedSha = state.sha256
            val actualSha = sha256OfFile(part)
            if (expectedSha != null && !TransferCodec.constantTimeEquals(expectedSha, actualSha)) {
                clearPartAndState(
                    id, gen, state,
                    TransferProgressEvent(
                        type = "transfer.done",
                        key = id,
                        name = state.key.name,
                        direction = "receive",
                        percent = percentOf(actual, state.size),
                        bytes = actual,
                        total = state.size,
                        ok = false,
                        from = state.from,
                        reason = "sha256_mismatch",
                        session = state.session,
                    ),
                )
                receiveThrottle.clear(id)
                respondError(socket, 422, "sha256_mismatch", mapOf("expected" to expectedSha, "actual" to actualSha))
                return@synchronized
            }
            // R81a review 必修⑤ + 三轮必修项⑤⑥: directory-level commit mutex; uniqueName
            // in final dir only + atomic rename from the verified reserved subdir.
            // No copy fallback (a failed rename keeps the .part and returns 500).
            val commit = synchronized(commitLock) {
                if (!isCurrentGen(gen) || !part.isFile ||
                    runCatching { part.canonicalFile.parentFile != partsDir(gen).canonicalFile }.getOrDefault(true)
                ) {
                    CommitOutcome.Err(500, "server_error")
                } else {
                    val chosen = try {
                        TransferCodec.uniqueName(dir, state.key.name)
                    } catch (_: IOException) {
                        null
                    }
                    when {
                        chosen == null -> CommitOutcome.Err(507, "no_space")
                        !part.renameTo(chosen) -> CommitOutcome.Err(500, "server_error")
                        else -> CommitOutcome.Ok(chosen)
                    }
                }
            }
            val finalFile = when (commit) {
                is CommitOutcome.Err -> {
                    respondError(socket, commit.status, commit.reason)
                    return@synchronized
                }
                is CommitOutcome.Ok -> commit.file
            }
            val committed = synchronized(stateLock) {
                val current = states[id]
                if (current == null || current.status != "ready" || !isCurrentGen(gen)) {
                    false
                } else {
                    states.remove(id)
                    pendingByKey.remove(state.key)
                    // Keep a small trail of completed ids so /v1/status can report "done",
                    // bounded by MAX_STATES (no 128 hardcode).
                    states[id] = state.copy(status = "done")
                    // R81b-③: 终态入队与状态迁移同临界区，保证 done 是该 key 最后一条事件。
                    emitEvent(
                        TransferProgressEvent(
                            type = "transfer.done",
                            key = id,
                            name = finalFile.name,
                            direction = "receive",
                            percent = 100,
                            bytes = actual,
                            total = state.size,
                            ok = true,
                            savedPath = finalFile.absolutePath,
                            from = state.from,
                            session = state.session,
                        ),
                    )
                    while (states.size > TransferCodec.MAX_STATES) {
                        val oldestDone = states.entries.firstOrNull { it.value.status == "done" } ?: break
                        states.remove(oldestDone.key)
                    }
                    true
                }
            }
            if (!committed) {
                if (isCurrentGen(gen)) runCatching { finalFile.delete() }
                if (isCurrentGen(gen)) respondError(socket, 404, "unknown_id")
                return@synchronized
            }
            runCatching {
                onHistory(
                    TransferHistoryRecord(
                        direction = "receive",
                        name = finalFile.name,
                        bytes = actual,
                        sha256 = actualSha,
                        peer = state.from,
                        status = "ok",
                        timestamp = clock(),
                    ),
                )
            }
            receiveThrottle.clear(id)
            respond(socket, 200, buildJsonObject {
                put("ok", true)
                put("bytes", actual)
                put("sha256", actualSha)
                put("shaVerified", expectedSha != null)
                put("name", finalFile.name)
            }.toString())
        }
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(TransferCodec.COPY_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return TransferCodec.hex(digest.digest())
    }

    private fun respondError(socket: Socket, status: Int, reason: String, extras: Map<String, Any?> = emptyMap()) {
        respond(socket, status, TransferCodec.jsonError(status, reason, extras).second)
    }

    private fun respond(socket: Socket, status: Int, body: String) {
        // R81a 三轮必修项⑥: stop() 之后不再写任何响应。
        if (stopped) return
        val payload = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status ${reasonPhrase(status)}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-store\r\n\r\n"
        val out: OutputStream = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(payload)
        out.flush()
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        422 -> "Unprocessable Entity"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        507 -> "Insufficient Storage"
        else -> "Error"
    }
}
