package com.dc.andagent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

data class TransferSendResult(
    val ok: Boolean,
    val bytes: Long = 0L,
    val sha256: String = "",
    val resumedFrom: Long = 0L,
    val shaVerified: Boolean = false,
    val name: String = "",
    val reason: String? = null,
    val message: String? = null,
    val httpCode: Int? = null,
    /** R81a 三轮必修项①: 对端 complete 响应里的 sha256/bytes 与本地计算值是否一致。 */
    val peerShaOk: Boolean = false,
    val peerBytesOk: Boolean = false,
) {
    val displayReason: String get() = when {
        reason == null -> "ok"
        message != null -> "$reason: $message"
        else -> reason
    }
}

/** Pure-JVM OkHttp sender implementing the `andagent-transfer/1` protocol. */
class TransferClient(
    private val connectTimeoutMs: Long = TransferCodec.CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Long = TransferCodec.READ_TIMEOUT_MS,
) {
    fun send(
        file: File,
        host: String,
        port: Int,
        auth: String,
        waitConfirmMs: Long = TransferCodec.DEFAULT_WAIT_CONFIRM_MS,
        timeoutMs: Long = TransferCodec.DEFAULT_DATA_TIMEOUT_MS,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
        /** R81a 收口轮必修④: 本次文件发送的绝对截止时间（墙钟毫秒）；null 时按 waitConfirmMs + timeoutMs 计算。 */
        deadlineAtMs: Long? = null,
    ): TransferSendResult {
        if (!file.isFile || !file.canRead()) {
            return failure("file_not_found")
        }
        val fileDeadline = deadlineAtMs ?: (
            System.currentTimeMillis() + waitConfirmMs.coerceAtLeast(0L) + timeoutMs.coerceAtLeast(1L)
        )
        val base = "http://${if (host.contains(':')) "[$host]" else host}:$port"
        val client = OkHttpClient.Builder()
            // R81a 三轮必修项③: 绝不自动跟随重定向，防止认证头/文件体被发往 Location 指向的其它地址；
            // 3xx 由 call() 按失败结果如实返回（reason=http_3xx）。
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs.coerceIn(1_000L, TransferCodec.MAX_DATA_TIMEOUT_MS), TimeUnit.MILLISECONDS)
            .build()
        try {
            val sha = TransferCodec.sha256Hex(file)
            val size = file.length()
            val prepareBody = buildJsonObject {
                put("name", file.name)
                put("size", size)
                put("sha256", sha)
            }.toString()
            val prepareTimeout = remainingCallTimeout(fileDeadline) ?: return failure("timeout")
            val prepare = call(client, base, "POST", "/v1/prepare", auth, jsonBody(prepareBody), prepareTimeout)
            if (!prepare.ok) return prepare.errorResult
            val prepareJson = TransferCodec.parseJsonObject(prepare.body)
            val id = TransferCodec.stringField(prepareJson, "id")
                ?: return failure("bad_response", httpCode = prepare.code)
            var status = TransferCodec.stringField(prepareJson, "status") ?: "ready"
            var resumeOffset = TransferCodec.longField(prepareJson, "resumeOffset") ?: 0L

            if (status == "pending") {
                val deadline = minOf(
                    System.currentTimeMillis() + waitConfirmMs.coerceAtLeast(0L),
                    fileDeadline,
                )
                while (status == "pending") {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) return failure("pending_timeout")
                    val check = try {
                        call(
                            client,
                            base,
                            "GET",
                            "/v1/status?id=$id",
                            auth,
                            null,
                            minOf(remaining, TransferCodec.MAX_WAIT_CONFIRM_MS).coerceAtLeast(1L),
                        )
                    } catch (_: InterruptedIOException) {
                        return failure("pending_timeout")
                    }
                    if (!check.ok) return check.errorResult
                    val json = TransferCodec.parseJsonObject(check.body)
                    status = TransferCodec.stringField(json, "status") ?: "unknown"
                    resumeOffset = TransferCodec.longField(json, "resumeOffset") ?: resumeOffset
                    if (status == "ready") break
                    if (status == "rejected") return failure("rejected", httpCode = check.code)
                    if (status == "unknown") return failure("unknown_id", httpCode = check.code)
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0L) return failure("pending_timeout")
                    try {
                        Thread.sleep(minOf(500L, left))
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return failure("pending_timeout")
                    }
                }
            }
            if (status != "ready") return failure(if (status == "rejected") "rejected" else "not_ready")

            val total = size
            val remainingBytes = (total - resumeOffset).coerceAtLeast(0L)
            val dataBody = streamingBody(file, resumeOffset, remainingBytes, total, onProgress)
            val uploadRemaining = fileDeadline - System.currentTimeMillis()
            if (uploadRemaining <= 0L) return failure("timeout").copy(resumedFrom = resumeOffset)
            val uploadTimeout = minOf(
                uploadRemaining,
                timeoutMs.coerceAtLeast(1L).coerceAtMost(TransferCodec.MAX_DATA_TIMEOUT_MS),
            )
            val data = call(
                client, base, "POST", "/v1/data?id=$id&offset=$resumeOffset", auth, dataBody, uploadTimeout,
            )
            if (!data.ok) return data.errorResult.copy(resumedFrom = resumeOffset)

            val completeTimeout = remainingCallTimeout(fileDeadline)
                ?: return failure("timeout").copy(resumedFrom = resumeOffset)
            val complete = call(client, base, "POST", "/v1/complete?id=$id", auth, jsonBody("{}"), completeTimeout)
            if (!complete.ok) return complete.errorResult.copy(resumedFrom = resumeOffset)
            val doneJson = TransferCodec.parseJsonObject(complete.body)
            if (TransferCodec.boolField(doneJson, "ok") != true) {
                val reason = TransferCodec.errorReason(complete.body)
                    ?.takeIf { TransferCodec.isKnownReason(it) } ?: "bad_response"
                return failure(reason, httpCode = complete.code)
                    .copy(resumedFrom = resumeOffset)
            }
            // R81a 三轮必修项①: 本地计算的 sha/size 是唯一事实源；对端响应字段仅作比对，
            // 不一致时如实标记 peerShaOk=false / peerBytesOk=false，绝不采信对端伪造值。
            val peerSha = TransferCodec.stringField(doneJson, "sha256")
            val peerBytes = TransferCodec.longField(doneJson, "bytes")
            val peerShaOk = peerSha != null && TransferCodec.constantTimeEquals(peerSha, sha)
            val peerBytesOk = peerBytes == total
            return TransferSendResult(
                ok = true,
                bytes = total,
                sha256 = sha,
                resumedFrom = resumeOffset,
                shaVerified = peerShaOk,
                name = file.name,
                peerShaOk = peerShaOk,
                peerBytesOk = peerBytesOk,
            )
        } catch (_: InterruptedIOException) {
            return failure("timeout")
        } catch (_: IOException) {
            return failure("network_error")
        } catch (_: Exception) {
            return failure("bad_response")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    /** Remaining absolute budget for prepare/complete, capped to a reasonable per-call ceiling. */
    private fun remainingCallTimeout(deadlineAtMs: Long): Long? {
        val remaining = deadlineAtMs - System.currentTimeMillis()
        if (remaining <= 0L) return null
        return minOf(remaining, TransferCodec.MAX_DATA_TIMEOUT_MS).coerceAtLeast(1L)
    }

    /** R81a review 必修⑩: message always comes from the local whitelist, never from the peer. */
    private fun failure(reason: String, httpCode: Int? = null): TransferSendResult =
        TransferSendResult(ok = false, reason = reason, message = TransferCodec.reasonText(reason), httpCode = httpCode)

    private fun jsonBody(body: String): RequestBody =
        RequestBody.create("application/json; charset=utf-8".toMediaType(), body)

    private fun streamingBody(
        file: File,
        offset: Long,
        length: Long,
        total: Long,
        onProgress: (sent: Long, total: Long) -> Unit,
    ): RequestBody = object : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength(): Long = length
        override fun writeTo(sink: BufferedSink) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val buffer = ByteArray(TransferCodec.COPY_BUFFER_BYTES)
                var sent = 0L
                while (sent < length) {
                    val toRead = minOf(length - sent, buffer.size.toLong()).toInt()
                    val n = raf.read(buffer, 0, toRead)
                    if (n <= 0) throw IOException("本地文件读取提前结束")
                    sink.write(buffer, 0, n)
                    sent += n
                    onProgress(offset + sent, total)
                }
            }
        }
    }

    private data class CallResult(val ok: Boolean, val code: Int, val body: String, val errorResult: TransferSendResult)

    private fun call(
        client: OkHttpClient,
        base: String,
        method: String,
        path: String,
        auth: String,
        body: RequestBody?,
        callTimeoutMs: Long,
    ): CallResult {
        val request = Request.Builder()
            .url(base + path)
            .header(TransferCodec.AUTH_HEADER, auth)
            .method(method, body)
            .build()
        val call = client.newCall(request)
        // R81a 收口轮必修④: per-call absolute deadline (covers connect + write + read).
        call.timeout().timeout(callTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        call.execute().use { response: Response ->
            val code = response.code
            // R81a review 必修⑩: bounded read (8KB) so a hostile peer cannot OOM the client.
            val text = response.body?.source()?.let { src ->
                val cap = TransferCodec.MAX_ERROR_BODY_BYTES
                try {
                    src.request(cap + 1L)
                } catch (e: InterruptedIOException) {
                    throw e
                } catch (_: IOException) {
                    // Short body / EOF is fine: read whatever is buffered below.
                }
                val buf = src.buffer
                val slice = buf.readUtf8(minOf(buf.size, cap.toLong()))
                if (buf.size > 0L) buf.skip(buf.size)
                slice
            }.orEmpty()
            if (response.isSuccessful) return CallResult(true, code, text, failure("bad_response", httpCode = code))
            // R81a review 必修⑩: peer reason must be whitelisted, and message is always local.
            val reason = TransferCodec.errorReason(text)?.takeIf { TransferCodec.isKnownReason(it) } ?: "http_$code"
            return CallResult(false, code, text, failure(reason, code))
        }
    }
}
