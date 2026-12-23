package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.security.SecureRandom

/** Pure-JVM protocol constants, codecs and data structures for R81a device-to-device transfer. */
object TransferCodec {
    const val PROTO = "andagent-transfer/1"
    const val DEFAULT_PORT = 8978
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535
    const val DEFAULT_MAX_FILE_BYTES = 1024L * 1024 * 1024
    const val MAX_PENDING = 16
    /** R81a review 必修⑧: total in-memory transfer states (pending + ready + done trail) cap. */
    const val MAX_STATES = 64
    const val MAX_HISTORY = 50
    const val REJECT_TTL_MS = 5 * 60 * 1000L
    const val MAX_HEAD_BYTES = 8192
    const val MAX_HEAD_LINES = 64
    const val MAX_PREPARE_BODY_BYTES = 8192
    /** R81a review 必修⑩: cap on error response bodies read by the client. */
    const val MAX_ERROR_BODY_BYTES = 8192
    const val COPY_BUFFER_BYTES = 64 * 1024
    const val RESERVE_SPACE_BYTES = 16L * 1024 * 1024
    const val AUTH_FAIL_LIMIT = 5
    const val AUTH_LOCK_MS = 60_000L
    const val CONNECT_TIMEOUT_MS = 15_000L
    const val READ_TIMEOUT_MS = 15_000L
    const val DEFAULT_DATA_TIMEOUT_MS = 120_000L
    const val MAX_DATA_TIMEOUT_MS = 600_000L
    const val DEFAULT_WAIT_CONFIRM_MS = 60_000L
    const val MAX_WAIT_CONFIRM_MS = 600_000L
    /** R81a 收口轮必修②: 服务器读取请求头/JSON 正文/上传正文的绝对期限。 */
    const val HEADER_DEADLINE_MS = 10_000L
    const val JSON_BODY_DEADLINE_MS = 10_000L
    const val DATA_BODY_DEADLINE_MS = 900_000L
    /** R81a 收口轮必修④: 多文件发送任务的总预算上限（25 分钟）。 */
    const val TOTAL_TASK_BUDGET_MS = 1_500_000L
    const val MAX_FILES_PER_SEND = 20
    const val AUTH_HEADER = "X-Andagent-Auth"

    const val NS_TRUST = "transfer_trust"
    const val NS_HISTORY = "transfer_history"
    const val KEY_SELF_TOKEN = "self_token"
    const val KEY_SELF_NAME = "self_name"
    const val KEY_HISTORY = "records"
    const val PEER_KEY_PREFIX = "peer:"

    private val HEX_LOWER = Regex("[0-9a-f]{64}")
    private val NICKNAME = Regex("[A-Za-z0-9_.-]{1,32}")
    private val JSON = Json { ignoreUnknownKeys = true }
    /** R81a 三轮必修项⑤: 与内部 .part 子目录及跨平台保留名冲突的名称一律拒绝。 */
    private val RESERVED_NAMES = setOf(
        ".transfer-parts", "con", "prn", "aux", "nul",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9",
    )
    private fun isReservedFileName(name: String): Boolean =
        name.lowercase().substringBefore('.') in RESERVED_NAMES

    fun generatePairingCode(random: SecureRandom = SecureRandom()): String =
        String.format("%06d", random.nextInt(1_000_000))

    fun normalizePairingCode(raw: String): String = raw.trim().replace(Regex("\\s+"), "")

    fun isSixDigitCode(code: String): Boolean =
        code.length == 6 && code.all { it in '0'..'9' }

    fun formatPairingCode(code: String): String {
        val digits = normalizePairingCode(code)
        return if (digits.length == 6) "${digits.take(3)} ${digits.takeLast(3)}" else "******"
    }

    /** Constant-time comparison after whitespace normalization; null when either side is malformed. */
    fun verifyPairingCode(input: String, expected: String): Boolean {
        val a = normalizePairingCode(input)
        val b = normalizePairingCode(expected)
        if (!isSixDigitCode(a) || !isSixDigitCode(b)) return false
        return constantTimeEquals(a, b)
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun generateToken(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return hex(bytes)
    }

    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (byte in bytes) {
            val v = byte.toInt() and 0xff
            append(digits[v ushr 4]).append(digits[v and 0x0f])
        }
    }

    fun isValidToken(token: String): Boolean = HEX_LOWER.matches(token)

    fun normalizeToken(raw: String): String = raw.trim().lowercase()

    fun verifyToken(input: String, expected: String): Boolean {
        val a = normalizeToken(input)
        val b = normalizeToken(expected)
        if (!isValidToken(a) || !isValidToken(b)) return false
        return constantTimeEquals(a, b)
    }

    /** Never returns enough characters to reconstruct a short secret such as a 6-digit code. */
    fun maskSecret(secret: String): String = when {
        secret.length <= 8 -> "****"
        else -> secret.take(4) + "…" + secret.takeLast(4)
    }

    fun isValidNickname(nickname: String): Boolean = NICKNAME.matches(nickname)

    /**
     * Keeps only the last path segment, removes control characters and edge
     * whitespace/dots, rejects empty / "." / ".." with a `file.bin` fallback,
     * and caps length at 128 while preserving the extension.
     */
    fun sanitizeFileName(raw: String): String {
        val lastSlash = maxOf(raw.lastIndexOf('/'), raw.lastIndexOf('\\'))
        val segment = raw.substring(lastSlash + 1)
            .filter { it.code >= 0x20 && it.code != 0x7f }
            .trim()
            .trimEnd('.')
            .trim()
        // R81a 三轮必修项⑤: 拒绝以 '.' 开头的文件名（如 .<id>.part）及保留名，
        // 防止最终落盘文件与内部临时文件/目录共享命名空间。
        if (segment.isEmpty() || segment.startsWith(".") || isReservedFileName(segment)) return "file.bin"
        val dot = segment.lastIndexOf('.')
        val ext = if (dot > 0 && dot < segment.length - 1) {
            // Keep compound extensions such as `.tar.gz` when shortening long names.
            val prevDot = segment.lastIndexOf('.', dot - 1)
            val extStart = if (prevDot > 0) prevDot else dot
            segment.substring(extStart).take(24)
        } else ""
        val stem = if (ext.isEmpty()) segment else segment.substring(0, segment.length - ext.length)
        val safeStem = stem.take((128 - ext.length).coerceAtLeast(1)).trimEnd('.', ' ').trim()
        val result = safeStem + ext
        return if (result.isEmpty() || result.startsWith(".") || isReservedFileName(result)) "file.bin" else result
    }

    /** Returns a non-colliding file inside [dir], adding ` (1)`, ` (2)`, ... before the extension. */
    fun uniqueName(dir: File, name: String): File {
        val safe = sanitizeFileName(name)
        val base = File(dir, safe)
        if (!base.exists()) return base
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        for (i in 1..9999) {
            val candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return File(dir, "$stem (${hex(SecureRandom().generateSeed(4))})$ext")
    }

    data class FileKey(val name: String, val size: Long, val sha256: String?)

    fun fileKey(name: String, size: Long, sha256: String?): FileKey =
        FileKey(sanitizeFileName(name), size, sha256?.lowercase())

    /**
     * R81a review 必修③: deterministic 16-hex transfer id derived from the file key
     * so a retained `.part` survives stop/start and prepare resumes from its offset.
     * [FileKey.name] is already sanitized (no newline/path separators).
     */
    fun deterministicId(key: FileKey): String {
        val seed = "$PROTO\n${key.name}\n${key.size}\n${key.sha256.orEmpty()}"
        return hex(MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))).substring(0, 16)
    }

    data class TransferHistoryRecord(
        val direction: String,
        val name: String,
        val bytes: Long,
        val sha256: String?,
        val peer: String?,
        val status: String,
        val timestamp: Long,
    )

    fun encodeHistory(records: List<TransferHistoryRecord>): String = buildJsonArray {
        for (r in records) {
            add(buildJsonObject {
                put("direction", r.direction)
                put("name", r.name)
                put("bytes", r.bytes)
                put("sha256", r.sha256?.let { JsonPrimitive(it) } ?: JsonNull)
                put("peer", r.peer?.let { JsonPrimitive(it) } ?: JsonNull)
                put("status", r.status)
                put("timestamp", r.timestamp)
            })
        }
    }.toString()

    /** Tolerates malformed JSON and partial/corrupt entries: degrades to an empty list. */
    fun decodeHistory(raw: String?): List<TransferHistoryRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptyList()
        return array.mapNotNull { node ->
            val obj = node as? JsonObject ?: return@mapNotNull null
            val direction = (obj["direction"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val bytes = (obj["bytes"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val sha = (obj["sha256"] as? JsonPrimitive)?.contentOrNull
            val peer = (obj["peer"] as? JsonPrimitive)?.contentOrNull
            val status = (obj["status"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val timestamp = (obj["timestamp"] as? JsonPrimitive)?.longOrNull ?: 0L
            TransferHistoryRecord(direction, name, bytes, sha, peer, status, timestamp)
        }
    }

    /** Prepends [record] and truncates to [max] newest-first entries. */
    fun appendHistory(
        raw: String?,
        record: TransferHistoryRecord,
        max: Int = MAX_HISTORY,
    ): String = encodeHistory((listOf(record) + decodeHistory(raw)).take(max))

    data class TransferPeer(
        val nickname: String,
        val host: String,
        val token: String,
        val addedAt: Long,
    )

    fun encodePeer(peer: TransferPeer): String = buildJsonObject {
        put("nickname", peer.nickname)
        put("host", peer.host)
        put("token", peer.token)
        put("addedAt", peer.addedAt)
    }.toString()

    fun decodePeer(raw: String?): TransferPeer? {
        if (raw.isNullOrBlank()) return null
        val obj = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        val nickname = (obj["nickname"] as? JsonPrimitive)?.contentOrNull ?: return null
        val host = (obj["host"] as? JsonPrimitive)?.contentOrNull ?: return null
        val token = (obj["token"] as? JsonPrimitive)?.contentOrNull ?: return null
        val addedAt = (obj["addedAt"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (!isValidNickname(nickname) || !isValidToken(token)) return null
        return TransferPeer(nickname, host, token, addedAt)
    }

    fun peerKey(nickname: String): String = PEER_KEY_PREFIX + nickname

    /** Parses `ip` or `ip:port`, defaulting to [defaultPort]; validates port range 1024..65535. */
    fun parseHostPort(input: String, defaultPort: Int = DEFAULT_PORT): Pair<String, Int> {
        val raw = input.trim().removePrefix("http://").removePrefix("https://")
        require(raw.isNotEmpty()) { "缺少 host" }
        val host: String
        val port: Int
        if (raw.startsWith("[")) {
            val end = raw.indexOf(']')
            require(end > 1) { "host 格式无效" }
            host = raw.substring(1, end)
            port = if (end + 1 < raw.length && raw[end + 1] == ':') {
                raw.substring(end + 2).toIntOrNull() ?: throw IllegalArgumentException("端口无效")
            } else defaultPort
        } else {
            val colon = raw.lastIndexOf(':')
            if (colon >= 0 && raw.indexOf(':') == colon) {
                host = raw.substring(0, colon)
                port = raw.substring(colon + 1).toIntOrNull() ?: throw IllegalArgumentException("端口无效")
            } else {
                host = raw
                port = defaultPort
            }
        }
        require(host.isNotEmpty() && !host.any { it.isWhitespace() || it == '/' }) { "host 格式无效" }
        require(port in MIN_PORT..MAX_PORT) { "端口必须在 $MIN_PORT..$MAX_PORT" }
        return host to port
    }

    /** Streams SHA-256 with a 64KB buffer; never loads the whole file into memory. */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    /**
     * R81a 收口轮必修①: resolves [file] canonically (following symlinks and `..`) and
     * returns it only when it equals or lives under one of [allowedRoots], using
     * [File.separator] as the path boundary (so `/Download2` is not treated as `/Download`).
     */
    fun canonicalAllowedFile(file: File, allowedRoots: List<File>): File? {
        return try {
            val canonical = file.canonicalFile
            val allowed = allowedRoots.any { root ->
                val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
                canonical == canonicalRoot || canonical.path.startsWith(canonicalRoot.path + File.separator)
            }
            if (allowed) canonical else null
        } catch (_: java.io.IOException) {
            null
        }
    }

    /** Maps a JSON error body (`{"ok":false,"reason":"..."}`) to a stable machine reason. */
    fun errorReason(body: String): String? {
        val obj = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        return (obj["reason"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["error"] as? JsonPrimitive)?.contentOrNull
    }

    private val REASON_TEXT = mapOf(
        "bad_auth" to "认证失败（配对码或令牌不对）",
        "too_many_attempts" to "认证失败次数过多，已被临时限流",
        "rejected" to "对端已拒绝此次传输",
        "pending_timeout" to "等待接收方确认超时：请让接收方调用 transfer_accept(action=list→accept)",
        "offset_mismatch" to "续传偏移不一致，请重新对齐分片",
        "sha256_mismatch" to "SHA-256 校验失败，接收端已丢弃损坏文件",
        "size_mismatch" to "文件大小不符，接收端已丢弃该临时文件",
        "too_large" to "文件超过对端单文件上限",
        "no_space" to "对端存储空间不足",
        "pending_full" to "对端待确认队列已满（最多 16 个）",
        "busy" to "对端传输会话已满，请稍后重试",
        "unknown_id" to "传输 ID 不存在或已失效",
        "not_ready" to "传输尚未获准，需接收方先 transfer_accept",
        "conflict" to "传输状态已被其它发送方占用，请重新发起传输",
        "forbidden" to "请求主体与该传输的创建者不一致，禁止接续或提交",
        "length_required" to "请求缺少 Content-Length",
        "bad_request" to "请求参数无效",
        "bad_sha256" to "sha256 必须是 64 位小写十六进制",
        "bad_pairing_code" to "配对码必须是 6 位数字",
        "not_found" to "对端不支持该接口",
        "method_not_allowed" to "HTTP 方法不允许",
        "server_error" to "对端内部错误",
        "queue_full" to "对端连接队列已满",
        "file_not_found" to "本地文件不存在或不可读",
        "network_error" to "网络连接失败",
        "timeout" to "网络超时",
        "path_not_allowed" to "本地路径不允许外发：仅限公共共享存储或本应用接收目录（transfers）",
        "request_timeout" to "请求读取超时（对端过慢）",
    )

    fun reasonText(reason: String): String = REASON_TEXT[reason] ?: "传输失败（$reason）"

    /** R81a review 必修⑩: only whitelisted machine reasons from a peer may reach output/history. */
    fun isKnownReason(reason: String): Boolean =
        REASON_TEXT.containsKey(reason) || Regex("http_\\d{3}").matches(reason)

    /** R81a review 必修⑩: untrusted peer reasons are dropped; only whitelisted reasons are surfaced. */
    fun readableReason(httpCode: Int, body: String): String {
        val reason = errorReason(body)?.takeIf { isKnownReason(it) } ?: "http_$httpCode"
        return "$reason: ${reasonText(reason)}"
    }

    /** R81a review 必修⑦: process-wide lock serializing composite KV read-modify-write operations. */
    object TransferKvTx {
        val lock = Any()
    }

    /** Read → append → trim to byte cap → write, all under [TransferKvTx.lock]; returns final record count. */
    fun appendHistoryTx(store: TransferStore, record: TransferHistoryRecord, maxBytes: Int): Int =
        synchronized(TransferKvTx.lock) {
            var next = appendHistory(store.readJson(KEY_HISTORY), record)
            while (next.toByteArray(Charsets.UTF_8).size > maxBytes) {
                val trimmed = decodeHistory(next).take(45)
                if (trimmed.isEmpty()) {
                    next = "[]"
                    break
                }
                next = encodeHistory(trimmed.dropLast(1))
            }
            store.writeJson(KEY_HISTORY, next)
            decodeHistory(next).size
        }

    /** Clears history under the same lock as [appendHistoryTx]; returns how many records were cleared. */
    fun clearHistoryTx(store: TransferStore): Int = synchronized(TransferKvTx.lock) {
        val count = decodeHistory(store.readJson(KEY_HISTORY)).size
        store.writeJson(KEY_HISTORY, "[]")
        count
    }

    /** Get-or-create self_token under [TransferKvTx.lock] so concurrent first use generates one token. */
    fun resolveTokenTx(
        store: TransferStore,
        generate: () -> String,
        isValid: (String) -> Boolean,
    ): String = synchronized(TransferKvTx.lock) {
        val existing = store.readJson(KEY_SELF_TOKEN)?.let { raw ->
            runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonPrimitive
        }?.contentOrNull
        if (existing != null && isValid(existing)) {
            existing
        } else {
            val generated = generate()
            store.writeJson(KEY_SELF_TOKEN, JsonPrimitive(generated).toString())
            generated
        }
    }

    private val EMPTY_JSON = JsonObject(emptyMap())

    fun parseJsonObject(raw: String): JsonObject =
        (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject) ?: EMPTY_JSON

    fun stringField(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull

    fun longField(obj: JsonObject, key: String): Long? =
        (obj[key] as? JsonPrimitive)?.longOrNull

    fun boolField(obj: JsonObject, key: String): Boolean? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    fun intField(obj: JsonObject, key: String): Int? =
        (obj[key] as? JsonPrimitive)?.intOrNull

    fun isHexSha256(value: String): Boolean = HEX_LOWER.matches(value)

    fun jsonError(status: Int, reason: String, extras: Map<String, Any?> = emptyMap()): Pair<Int, String> =
        status to buildJsonObject {
            put("ok", false)
            put("reason", reason)
            put("message", reasonText(reason))
            for ((k, v) in extras) {
                when (v) {
                    null -> put(k, JsonNull)
                    is Int -> put(k, v)
                    is Long -> put(k, v)
                    is Boolean -> put(k, v)
                    else -> put(k, v.toString())
                }
            }
        }.toString()
}

/** Isolated KV access for the transfer subsystem; implemented by KvStore on Android and a map in tests. */
interface TransferStore {
    fun readJson(key: String): String?
    fun writeJson(key: String, value: String)
    fun deleteJson(key: String) { writeJson(key, "") }
    fun keys(prefix: String): List<String> = emptyList()
}

typealias TransferHistoryRecord = TransferCodec.TransferHistoryRecord
