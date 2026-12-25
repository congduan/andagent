package com.dc.andagent.llama

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** R80③: outcome of one local generation served by the loopback endpoint. */
internal sealed interface LocalLlmOutcome {
    /**
     * [finishReason] mirrors OpenAI's contract: `"length"` when generation hit
     * the `max_tokens` cap (output truncated), `"stop"` otherwise.
     */
    data class Ok(val text: String, val tokens: Int, val finishReason: String = "stop") : LocalLlmOutcome
    data class Fail(val status: Int, val message: String) : LocalLlmOutcome
}

/**
 * R80③: pure-JVM wire helpers for [LocalLlmServer] (no Android APIs so plain
 * JUnit tests cover every branch). The endpoint disguises the bundled
 * llama.cpp model as a standard OpenAI `/v1/chat/completions` target so the
 * WebView frontend keeps a single request path.
 *
 * Known, documented boundaries:
 * - ChatML (Qwen2.5) prompt is assembled here because `llama_jni.cpp` tokenizes
 *   the raw prompt string; n_ctx is 2048, so the prompt is budgeted by a
 *   conservative character estimate (CJK = 1 token, other = 0.3 token).
 * - `LlamaNative.generate` returns the whole completion at once, so SSE events
 *   are emitted in slices after generation finishes (not token-by-token).
 * - `tools`/`tool_choice` are ignored; the 0.5B model cannot do tool calls.
 */
internal object LocalLlmWire {
    const val DEFAULT_PORT = 8766
    const val MAX_PROMPT_TOKENS = 1500
    const val MAX_TOKENS_CAP = 512

    sealed interface PromptPlan {
        data class Ok(val prompt: String, val promptTokens: Int, val dropped: Int) : PromptPlan
        data class Error(val message: String) : PromptPlan
    }

    private data class ChatMsg(val role: String, val text: String)

    private sealed interface MsgParse {
        data class Ok(val text: String) : MsgParse
        data class Err(val message: String) : MsgParse
    }

    /** Conservative token estimate: CJK code points 1.0 token, everything else 0.3 token. */
    fun estimateTokens(text: String): Int {
        var units = 0L
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            units += if (cp >= 0x2E80) 10L else 3L
            i += Character.charCount(cp)
        }
        return ((units + 9L) / 10L).toInt()
    }

    /** Cut [text] to at most [maxTokens] by [estimateTokens], never splitting a surrogate pair. */
    fun truncateToTokens(text: String, maxTokens: Int, keepTail: Boolean): String {
        if (maxTokens <= 0 || text.isEmpty()) return ""
        val budget = maxTokens.toLong() * 10L
        var units = 0L
        if (!keepTail) {
            val sb = StringBuilder()
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val w = if (cp >= 0x2E80) 10L else 3L
                if (units + w > budget) break
                sb.appendCodePoint(cp)
                units += w
                i += Character.charCount(cp)
            }
            return sb.toString()
        }
        val points = ArrayList<Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            points.add(cp)
            i += Character.charCount(cp)
        }
        val kept = ArrayList<Int>()
        for (idx in points.indices.reversed()) {
            val cp = points[idx]
            val w = if (cp >= 0x2E80) 10L else 3L
            if (units + w > budget) break
            kept.add(cp)
            units += w
        }
        val sb = StringBuilder()
        for (idx in kept.indices.reversed()) sb.appendCodePoint(kept[idx])
        return sb.toString()
    }

    private fun normalizeRole(raw: String): String? = when (raw) {
        "developer", "system" -> "system"
        "user", "assistant", "tool" -> raw
        else -> null
    }

    private fun parseContent(raw: JsonElement?): MsgParse {
        return when (raw) {
            null, JsonNull -> MsgParse.Ok("")
            is JsonPrimitive -> if (raw.isString) MsgParse.Ok(raw.content) else MsgParse.Err("content 必须是字符串或文本数组")
            is JsonArray -> {
                val sb = StringBuilder()
                for ((idx, item) in raw.withIndex()) {
                    val obj = item as? JsonObject ?: return MsgParse.Err("content[$idx] 必须是对象")
                    val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
                    if (type != "text") return MsgParse.Err("本地端点不支持非文本内容（type=${type.ifEmpty { "?" }}）")
                    val textEl = obj["text"]
                    when {
                        textEl == null || textEl is JsonNull -> {}
                        textEl is JsonPrimitive && textEl.isString -> sb.append(textEl.content)
                        else -> return MsgParse.Err("content[$idx].text 必须是字符串")
                    }
                }
                MsgParse.Ok(sb.toString())
            }
            else -> MsgParse.Err("content 必须是字符串或文本数组")
        }
    }

    private fun toolCallNames(message: JsonObject): List<String>? {
        val calls = message["tool_calls"] as? JsonArray ?: return null
        return calls.map { item ->
            val fn = (item as? JsonObject)?.get("function") as? JsonObject
            (fn?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "?"
        }
    }

    private fun renderBlock(role: String, text: String): String = "<|im_start|>$role\n$text<|im_end|>\n"

    private const val ASSISTANT_HEAD = "<|im_start|>assistant\n"
    private const val SYSTEM_HEAD = "<|im_start|>system\n"
    private const val SYSTEM_TAIL = "<|im_end|>\n"
    private const val TRUNCATED_MARK = "…[truncated]"
    private const val LEADING_ELLIPSIS = "…"

    /**
     * Build a ChatML prompt from OpenAI `messages` within [budgetTokens].
     * System messages are merged and capped at 1/3 of the budget (head kept);
     * the most recent message is always kept (tail kept when truncated) and
     * older messages are included newest-first until the budget is exhausted.
     */
    fun buildPrompt(messages: JsonArray, budgetTokens: Int = MAX_PROMPT_TOKENS): PromptPlan {
        if (messages.isEmpty()) return PromptPlan.Error("缺少 messages")
        val systemParts = ArrayList<String>()
        val chat = ArrayList<ChatMsg>()
        for ((idx, el) in messages.withIndex()) {
            val obj = el as? JsonObject ?: return PromptPlan.Error("messages[$idx] 必须是对象")
            val roleRaw = (obj["role"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return PromptPlan.Error("messages[$idx] 缺少 role")
            val role = normalizeRole(roleRaw) ?: return PromptPlan.Error("不支持的 role: $roleRaw")
            val parsed = parseContent(obj["content"])
            if (parsed is MsgParse.Err) return PromptPlan.Error(parsed.message)
            var text = (parsed as MsgParse.Ok).text
            if (role == "assistant") {
                val calls = toolCallNames(obj)
                if (!calls.isNullOrEmpty()) {
                    val rendered = "[tool_calls: ${calls.joinToString(", ")}]"
                    text = if (text.isBlank()) rendered else text + "\n" + rendered
                }
            }
            if (role == "tool") text = "[tool result]\n" + text
            if (role == "system") systemParts.add(text) else chat.add(ChatMsg(role, text))
        }
        if (chat.isEmpty()) return PromptPlan.Error("缺少对话消息（至少一条 user/assistant/tool）")
        val budget = minOf(budgetTokens, MAX_PROMPT_TOKENS).coerceAtLeast(0)
        // Reserve the trailing assistant header up front so the final prompt
        // (blocks + ASSISTANT_HEAD) can never overshoot the budget.
        val usable = (budget - estimateTokens(ASSISTANT_HEAD)).coerceAtLeast(0)
        val systemBudget = usable / 3
        val systemText = systemParts.joinToString("\n\n")
        var systemBlock = ""
        if (systemText.isNotBlank()) {
            val full = SYSTEM_HEAD + systemText + SYSTEM_TAIL
            if (estimateTokens(full) <= systemBudget) {
                systemBlock = full
            } else {
                var lo = 0
                var hi = estimateTokens(systemText)
                var best = ""
                while (lo <= hi) {
                    val mid = (lo + hi) / 2
                    val cand = SYSTEM_HEAD + truncateToTokens(systemText, mid, false) + TRUNCATED_MARK + SYSTEM_TAIL
                    if (estimateTokens(cand) <= systemBudget) {
                        best = cand
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
                systemBlock = best
            }
        }
        val rest = (usable - estimateTokens(systemBlock)).coerceAtLeast(0)
        val chosen = ArrayDeque<ChatMsg>()
        var used = 0
        var dropped = 0
        for (i in chat.indices.reversed()) {
            val msg = chat[i]
            val isNewest = i == chat.size - 1
            val block = renderBlock(msg.role, msg.text)
            val tokens = estimateTokens(block)
            if (used + tokens <= rest) {
                chosen.addFirst(msg)
                used += tokens
                continue
            }
            if (isNewest) {
                val room = rest - used
                var lo = 0
                var hi = estimateTokens(msg.text)
                var best: String? = null
                while (lo <= hi) {
                    val mid = (lo + hi) / 2
                    val cand = renderBlock(msg.role, LEADING_ELLIPSIS + truncateToTokens(msg.text, mid, true))
                    if (estimateTokens(cand) <= room) {
                        best = LEADING_ELLIPSIS + truncateToTokens(msg.text, mid, true)
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
                if (best == null) return PromptPlan.Error("提示词预算不足，无法容纳最新消息")
                chosen.addFirst(ChatMsg(msg.role, best))
                used += estimateTokens(renderBlock(msg.role, best))
                dropped += i
                break
            }
            dropped += i + 1
            break
        }
        val sb = StringBuilder()
        sb.append(systemBlock)
        for (msg in chosen) sb.append(renderBlock(msg.role, msg.text))
        sb.append(ASSISTANT_HEAD)
        val prompt = sb.toString()
        val promptTokens = estimateTokens(prompt)
        if (promptTokens > budget) return PromptPlan.Error("提示词超出预算")
        return PromptPlan.Ok(prompt, promptTokens, dropped)
    }

    fun completionId(nowMs: Long): String {
        val rand = SecureRandom().nextInt(0x1000000)
        return "chatcmpl-" + java.lang.Long.toHexString(nowMs and 0xFFFFFFFFFFL) + String.format("%06x", rand)
    }

    /** Split [text] into [chunkChars]-sized slices without splitting surrogate pairs. */
    fun splitContent(text: String, chunkChars: Int = 80): List<String> {
        if (text.isEmpty()) return emptyList()
        val size = chunkChars.coerceAtLeast(1)
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            var end = minOf(i + size, text.length)
            if (end < text.length && Character.isHighSurrogate(text[end - 1])) end += 1
            out.add(text.substring(i, end))
            i = end
        }
        return out
    }

    fun modelsBody(model: String?, created: Long): String = buildJsonObject {
        put("object", "list")
        putJsonArray("data") {
            if (!model.isNullOrBlank()) {
                add(buildJsonObject {
                    put("id", model)
                    put("object", "model")
                    put("created", created)
                    put("owned_by", "andagent-local")
                })
            }
        }
    }.toString()

    private fun usageJson(promptTokens: Int, completionTokens: Int): JsonObject = buildJsonObject {
        put("prompt_tokens", promptTokens)
        put("completion_tokens", completionTokens)
        put("total_tokens", promptTokens + completionTokens)
    }

    fun completionBody(
        id: String,
        model: String,
        created: Long,
        text: String,
        promptTokens: Int,
        completionTokens: Int,
        finishReason: String = "stop",
    ): String =
        buildJsonObject {
            put("id", id)
            put("object", "chat.completion")
            put("created", created)
            put("model", model)
            putJsonArray("choices") {
                add(buildJsonObject {
                    put("index", 0)
                    putJsonObject("message") {
                        put("role", "assistant")
                        put("content", text)
                    }
                    put("finish_reason", finishReason)
                })
            }
            put("usage", usageJson(promptTokens, completionTokens))
        }.toString()

    fun sseEvents(
        id: String,
        model: String,
        created: Long,
        text: String,
        promptTokens: Int,
        completionTokens: Int,
        includeUsage: Boolean,
        finishReason: String = "stop",
    ): List<String> {
        val events = ArrayList<String>()
        fun chunk(delta: JsonObject, finish: String?): String = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            putJsonArray("choices") {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", delta)
                    put("finish_reason", finish)
                })
            }
        }.toString()
        events.add("data: " + chunk(buildJsonObject { put("role", "assistant"); put("content", "") }, null) + "\n\n")
        for (piece in splitContent(text)) {
            events.add("data: " + chunk(buildJsonObject { put("content", piece) }, null) + "\n\n")
        }
        events.add("data: " + chunk(JsonObject(emptyMap()), finishReason) + "\n\n")
        if (includeUsage) {
            val usageEvent = buildJsonObject {
                put("id", id)
                put("object", "chat.completion.chunk")
                put("created", created)
                put("model", model)
                putJsonArray("choices") {}
                put("usage", usageJson(promptTokens, completionTokens))
            }.toString()
            events.add("data: $usageEvent\n\n")
        }
        return events
    }

    fun sseDone(): String = "data: [DONE]\n\n"

    fun errorBody(message: String, type: String = "invalid_request_error"): String = buildJsonObject {
        putJsonObject("error") {
            put("message", message)
            put("type", type)
            put("code", JsonNull)
        }
    }.toString()
}

/**
 * R80③: loopback HTTP/1.1 server exposing an OpenAI-compatible surface backed
 * by the in-app llama.cpp model. Pure JVM (no Android APIs).
 *
 * - Binds 127.0.0.1 only; every `/v1/...` call needs `Authorization: Bearer <token>`
 * - Endpoints: `GET /v1/models`, `POST /v1/chat/completions` (JSON or SSE).
 * - One request thread per connection from a cached daemon pool; failures in
 *   one connection never disturb the accept loop.
 */
internal class LocalLlmServer(
    private val token: () -> String,
    private val model: () -> String?,
    private val generate: (prompt: String, maxTokens: Int, temperature: Float) -> LocalLlmOutcome,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whole-request deadline (head + body) for one connection; bounds slow-loris clients. */
    private val requestDeadlineMs: Long = 10_000,
) {
    companion object {
        const val MAX_CONNECTIONS = 16
    }

    private val threadFactory = object : ThreadFactory {
        private val seq = AtomicInteger(1)
        override fun newThread(r: Runnable): Thread = Thread(r, "llm-local-${seq.getAndIncrement()}").apply { isDaemon = true }
    }
    private val stateLock = Any()
    private val activeSockets = HashSet<Socket>()
    private val activeConnections = AtomicInteger(0)
    private var pool: ExecutorService? = null
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var actualPort = 0
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running
    val boundPort: Int get() = actualPort

    /** Starts listening on 127.0.0.1:[port] (0 picks an ephemeral port). Returns the bound port. */
    @Synchronized fun start(port: Int): Int {
        require(port == 0 || port in 1024..65535) { "端口需在 1024-65535 或 0" }
        if (running) stop()
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        } catch (e: Exception) {
            runCatching { ss.close() }
            throw e
        }
        val newPool = Executors.newCachedThreadPool(threadFactory)
        val thread = Thread({
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                var rejected = false
                var submitFailed = false
                var stopLoop = false
                synchronized(stateLock) {
                    if (!running || socket !== ss) {
                        runCatching { client.close() }
                        stopLoop = true
                    } else {
                        val count = activeConnections.incrementAndGet()
                        if (count > MAX_CONNECTIONS) {
                            activeConnections.decrementAndGet()
                            rejected = true
                        } else {
                            activeSockets.add(client)
                            runCatching { newPool.execute { handle(client) } }.onFailure {
                                activeSockets.remove(client)
                                activeConnections.decrementAndGet()
                                submitFailed = true
                            }
                        }
                    }
                }
                if (stopLoop) break
                if (rejected) {
                    rejectTooMany(client)
                    continue
                }
                if (submitFailed) {
                    runCatching { client.close() }
                    continue
                }
            }
        }, "llm-local-server").apply { isDaemon = true }
        synchronized(stateLock) {
            socket = ss
            pool = newPool
            actualPort = ss.localPort
            running = true
            acceptThread = thread
        }
        thread.start()
        return ss.localPort
    }

    private fun rejectTooMany(client: Socket) {
        try {
            client.soTimeout = 1000
            respond(client.getOutputStream(), 503, LocalLlmWire.errorBody("连接过多，请稍后再试", "server_error"))
        } catch (_: Exception) {
        } finally {
            runCatching { client.close() }
        }
    }

    @Synchronized fun stop() {
        var oldPool: ExecutorService? = null
        var thread: Thread? = null
        synchronized(stateLock) {
            running = false
            for (client in activeSockets) runCatching { client.close() }
            activeSockets.clear()
            activeConnections.set(0)
            runCatching { socket?.close() }
            socket = null
            oldPool = pool
            pool = null
            thread = acceptThread
            acceptThread = null
            actualPort = 0
        }
        runCatching { thread?.interrupt() }
        runCatching { oldPool?.shutdownNow() }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class RequestHead(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val contentLength: Long,
    )

    private sealed interface HeadResult {
        data class Ok(val head: RequestHead) : HeadResult
        data class Reject(val status: Int, val message: String) : HeadResult
    }

    private sealed interface BodyResult {
        data class Ok(val body: String) : BodyResult
        data object Malformed : BodyResult
        data object TimedOut : BodyResult
    }

    private fun remainingMs(deadlineNs: Long): Long = (deadlineNs - System.nanoTime()) / 1_000_000L

    private fun handle(client: Socket) {
        try {
            client.use { sock ->
                sock.soTimeout = 30_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()
                val deadlineNs = System.nanoTime() + requestDeadlineMs * 1_000_000L
                val head = when (val read = readHead(input, sock, deadlineNs)) {
                    is HeadResult.Reject -> return respond(out, read.status, LocalLlmWire.errorBody(read.message))
                    is HeadResult.Ok -> read.head
                }
                if (head.method.equals("OPTIONS", true)) {
                    respond(out, 204, "", contentType = null)
                    return
                }
                // Auth is checked from the head alone: an unauthenticated client
                // never gets to stream a body at us.
                val auth = head.headers["authorization"].orEmpty()
                val expected = "Bearer " + token()
                if (!MessageDigest.isEqual(auth.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))) {
                    respond(
                        out, 401, LocalLlmWire.errorBody("unauthorized", "authentication_error"),
                        extra = mapOf("WWW-Authenticate" to "Bearer"),
                    )
                    return
                }
                val body = when (val read = readBody(input, sock, head.contentLength, deadlineNs)) {
                    is BodyResult.Ok -> read.body
                    is BodyResult.TimedOut -> return respond(out, 408, LocalLlmWire.errorBody("请求读取超时", "server_error"))
                    is BodyResult.Malformed -> return respond(out, 400, LocalLlmWire.errorBody("malformed request"))
                }
                val request = HttpRequest(head.method, head.path, head.headers, body)
                val path = request.path.substringBefore('?').trimEnd('/')
                val method = request.method.uppercase()
                when {
                    path == "/v1/models" && method == "GET" -> respond(out, 200, LocalLlmWire.modelsBody(model(), clock() / 1000))
                    path == "/v1/chat/completions" && method == "POST" -> chat(request, out)
                    path == "/v1/models" || path == "/v1/chat/completions" -> respond(out, 405, LocalLlmWire.errorBody("method not allowed"))
                    else -> respond(out, 404, LocalLlmWire.errorBody("not found"))
                }
            }
        } catch (_: IOException) {
        } catch (_: Exception) {
        } finally {
            synchronized(stateLock) {
                if (activeSockets.remove(client)) activeConnections.decrementAndGet()
            }
        }
    }

    private fun numberOrNull(el: JsonElement?): Double? = when (el) {
        is JsonPrimitive -> if (el.isString) el.content.trim().toDoubleOrNull() else el.content.toDoubleOrNull()
        else -> null
    }

    private fun chat(req: HttpRequest, out: OutputStream) {
        val root = runCatching { Json.parseToJsonElement(req.body) }.getOrNull() as? JsonObject
            ?: return respond(out, 400, LocalLlmWire.errorBody("请求体不是 JSON 对象"))
        val messages = root["messages"] as? JsonArray
        if (messages == null || messages.isEmpty()) return respond(out, 400, LocalLlmWire.errorBody("缺少 messages"))
        val plan = when (val built = LocalLlmWire.buildPrompt(messages)) {
            is LocalLlmWire.PromptPlan.Error -> return respond(out, 400, LocalLlmWire.errorBody(built.message))
            is LocalLlmWire.PromptPlan.Ok -> built
        }
        var maxTokens = 256
        if (root.containsKey("max_tokens") && root["max_tokens"] !is JsonNull) {
            val v = numberOrNull(root["max_tokens"])
            if (v == null || !v.isFinite() || v <= 0.0 || v != Math.floor(v) || v > Int.MAX_VALUE) {
                return respond(out, 400, LocalLlmWire.errorBody("max_tokens 必须是正整数"))
            }
            maxTokens = v.toInt().coerceAtMost(LocalLlmWire.MAX_TOKENS_CAP)
        }
        var temperature = 0.7f
        if (root.containsKey("temperature") && root["temperature"] !is JsonNull) {
            val v = numberOrNull(root["temperature"])
            if (v == null || !v.isFinite() || v < 0.0 || v > 2.0) {
                return respond(out, 400, LocalLlmWire.errorBody("temperature 需在 0..2"))
            }
            temperature = v.toFloat()
        }
        if (root.containsKey("n") && root["n"] !is JsonNull) {
            val n = numberOrNull(root["n"])
            if (n == null || n != 1.0) return respond(out, 400, LocalLlmWire.errorBody("仅支持 n=1"))
        }
        val stream = (root["stream"] as? JsonPrimitive)?.content?.trim()?.equals("true", true) == true
        val includeUsage = ((root["stream_options"] as? JsonObject)?.get("include_usage") as? JsonPrimitive)
            ?.content?.trim()?.equals("true", true) == true
        val loaded = model() ?: return respond(out, 503, LocalLlmWire.errorBody("本地模型未加载：先调用 llama_load"))
        val outcome = try {
            generate(plan.prompt, maxTokens, temperature)
        } catch (e: Exception) {
            LocalLlmOutcome.Fail(500, "本地生成失败：${e.message ?: e.javaClass.simpleName}")
        }
        when (outcome) {
            is LocalLlmOutcome.Fail -> respond(out, outcome.status, LocalLlmWire.errorBody(outcome.message, "server_error"))
            is LocalLlmOutcome.Ok -> {
                val now = clock()
                val created = now / 1000
                val id = LocalLlmWire.completionId(now)
                if (stream) {
                    streamEvents(
                        out,
                        LocalLlmWire.sseEvents(id, loaded, created, outcome.text, plan.promptTokens, outcome.tokens, includeUsage, outcome.finishReason),
                    )
                } else {
                    respond(out, 200, LocalLlmWire.completionBody(id, loaded, created, outcome.text, plan.promptTokens, outcome.tokens, outcome.finishReason))
                }
            }
        }
    }

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Headers" to "authorization, content-type",
        "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
    )

    private fun streamEvents(out: OutputStream, events: List<String>) {
        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n")
            corsHeaders().forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }
        try {
            out.write(head.toByteArray(Charsets.US_ASCII))
            for (event in events) {
                out.write(event.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            out.write(LocalLlmWire.sseDone().toByteArray(Charsets.UTF_8))
            out.flush()
        } catch (_: IOException) {
        }
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "OK"
    }

    private fun respond(
        out: OutputStream,
        code: Int,
        body: String,
        extra: Map<String, String> = emptyMap(),
        contentType: String? = "application/json; charset=utf-8",
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
            if (contentType != null) append("Content-Type: ").append(contentType).append("\r\n")
            if (code != 204) append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n")
            corsHeaders().forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            extra.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.US_ASCII))
        if (bytes.isNotEmpty() && code != 204) out.write(bytes)
        out.flush()
    }

    /** Read the request line + headers only; body bytes stay unread in the socket. */
    private fun readHead(input: InputStream, sock: Socket, deadlineNs: Long): HeadResult {
        val head = ByteArrayOutputStream()
        var tail = 0
        while (true) {
            val left = remainingMs(deadlineNs)
            if (left <= 0) return HeadResult.Reject(408, "请求读取超时")
            runCatching { sock.soTimeout = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1) }
            val b = try {
                input.read()
            } catch (_: java.net.SocketTimeoutException) {
                return HeadResult.Reject(408, "请求读取超时")
            }
            if (b < 0) return HeadResult.Reject(400, "malformed request")
            head.write(b)
            if (head.size() > 64 * 1024) return HeadResult.Reject(400, "malformed request")
            tail = (tail shl 8) or b
            if (tail == 0x0D0A0D0A) break
        }
        val lines = head.toString("UTF-8").split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return HeadResult.Reject(400, "malformed request")
        if (requestLine.size < 2) return HeadResult.Reject(400, "malformed request")
        val headers = LinkedHashMap<String, String>()
        val contentLengths = ArrayList<String>()
        var hasTransferEncoding = false
        for (line in lines.drop(1)) {
            val at = line.indexOf(':')
            if (at <= 0) continue
            val name = line.substring(0, at).trim().lowercase()
            val value = line.substring(at + 1).trim()
            if (name == "content-length") {
                contentLengths.add(value)
            } else {
                if (name == "transfer-encoding") hasTransferEncoding = true
                headers[name] = value
            }
        }
        if (hasTransferEncoding) return HeadResult.Reject(400, "不支持 Transfer-Encoding")
        if (contentLengths.size > 1) return HeadResult.Reject(400, "重复的 Content-Length")
        val rawLength = contentLengths.firstOrNull()
        if (rawLength != null) headers["content-length"] = rawLength
        val length = if (rawLength == null) 0L else {
            if (rawLength.isEmpty() || !rawLength.all { it in '0'..'9' }) {
                return HeadResult.Reject(400, "Content-Length 必须是非负整数")
            }
            rawLength.toLongOrNull() ?: return HeadResult.Reject(400, "Content-Length 必须是非负整数")
        }
        if (length > 2L * 1024 * 1024) return HeadResult.Reject(413, "请求体过大")
        return HeadResult.Ok(RequestHead(requestLine[0], requestLine[1], headers, length))
    }

    /** Read exactly [length] body bytes, bounded by the shared whole-request deadline. */
    private fun readBody(input: InputStream, sock: Socket, length: Long, deadlineNs: Long): BodyResult {
        if (length == 0L) return BodyResult.Ok("")
        val bytes = ByteArray(length.toInt())
        var read = 0
        while (read < bytes.size) {
            val left = remainingMs(deadlineNs)
            if (left <= 0) return BodyResult.TimedOut
            runCatching { sock.soTimeout = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1) }
            val n = try {
                input.read(bytes, read, bytes.size - read)
            } catch (_: java.net.SocketTimeoutException) {
                return BodyResult.TimedOut
            } catch (_: IOException) {
                return BodyResult.Malformed
            }
            if (n < 0) return BodyResult.Malformed
            read += n
        }
        return BodyResult.Ok(String(bytes, Charsets.UTF_8))
    }
}
