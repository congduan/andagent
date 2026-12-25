package com.dc.andagent.llama

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.util.concurrent.TimeUnit

class LocalLlmServerTest {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun parseJson(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun msg(role: String, content: String): JsonObject = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    private fun okPlan(messages: JsonArray, budget: Int = LocalLlmWire.MAX_PROMPT_TOKENS): LocalLlmWire.PromptPlan.Ok =
        LocalLlmWire.buildPrompt(messages, budget) as LocalLlmWire.PromptPlan.Ok

    private fun errorOf(messages: JsonArray): String =
        (LocalLlmWire.buildPrompt(messages) as LocalLlmWire.PromptPlan.Error).message

    private fun userArray(vararg texts: String): JsonArray = JsonArray(texts.map { msg("user", it) })

    // ---------- wire: prompt ----------

    @Test fun buildPromptBasicChatMl() {
        val plan = okPlan(buildJsonArray { add(msg("system", "You are terse.")); add(msg("user", "hi")) })
        assertEquals(
            "<|im_start|>system\nYou are terse.<|im_end|>\n<|im_start|>user\nhi<|im_end|>\n<|im_start|>assistant\n",
            plan.prompt,
        )
        assertEquals(0, plan.dropped)
        assertTrue(plan.promptTokens in 1..LocalLlmWire.MAX_PROMPT_TOKENS)
    }

    @Test fun buildPromptAcceptsTextParts() {
        val content = buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", "a") })
            add(buildJsonObject { put("type", "text"); put("text", "b") })
        }
        val messages = buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", content) }) }
        val plan = okPlan(messages)
        assertTrue(plan.prompt.contains("<|im_start|>user\nab<|im_end|>\n"))
    }

    @Test fun buildPromptRejectsNonTextParts() {
        val content = buildJsonArray {
            add(buildJsonObject { put("type", "image_url") })
        }
        val messages = buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", content) }) }
        assertTrue(errorOf(messages).contains("非文本"))
    }

    @Test fun buildPromptRejectsUnknownRoleAndMapsDeveloper() {
        val unknown = buildJsonArray { add(msg("wizard", "hi")) }
        assertTrue(errorOf(unknown).contains("不支持的 role"))
        val builder = buildJsonArray {
            add(msg("developer", "rules"))
            add(msg("user", "hi"))
        }
        val plan = okPlan(builder)
        assertTrue(plan.prompt.startsWith("<|im_start|>system\nrules<|im_end|>\n"))
    }

    @Test fun buildPromptFlattensToolCallsAndToolResults() {
        val withCalls = JsonObject(
            mapOf(
                "role" to JsonPrimitive("assistant"),
                "content" to JsonNull,
                "tool_calls" to buildJsonArray {
                    add(buildJsonObject { putJsonObject("function") { put("name", "get_time") } })
                },
            ),
        )
        val messages = JsonArray(listOf(withCalls, msg("user", "hi"), msg("tool", "12:00")))
        val plan = okPlan(messages)
        assertTrue(plan.prompt.contains("[tool_calls: get_time]"))
        assertTrue(plan.prompt.contains("[tool result]\n12:00"))
    }

    @Test fun buildPromptDropsOlderMessagesToFitBudget() {
        val texts = (0 until 20).map { "message-$it " + "x".repeat(600) }
        val plan = okPlan(userArray(*texts.toTypedArray()))
        assertTrue(plan.dropped > 0)
        assertTrue(plan.promptTokens <= LocalLlmWire.MAX_PROMPT_TOKENS)
        assertTrue(plan.prompt.contains("message-19 "))
        assertFalse(plan.prompt.contains("message-0 "))
    }

    @Test fun buildPromptTruncatesOversizedNewestMessage() {
        val emoji = "😀"
        val huge = emoji.repeat(2000)
        val plan = okPlan(userArray(huge))
        assertTrue(plan.promptTokens <= LocalLlmWire.MAX_PROMPT_TOKENS)
        assertTrue(plan.prompt.contains("…"))
        assertTrue(plan.prompt.contains(emoji))
        // No lone surrogate may survive truncation: UTF-8 roundtrip must be lossless.
        assertEquals(plan.prompt, String(plan.prompt.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test fun estimateTokensWeightsCjkHeavier() {
        assertEquals(0, LocalLlmWire.estimateTokens(""))
        assertEquals(3, LocalLlmWire.estimateTokens("abcdefghij"))
        assertEquals(2, LocalLlmWire.estimateTokens("你好"))
        assertEquals(3, LocalLlmWire.estimateTokens("你好吗"))
        assertTrue(LocalLlmWire.estimateTokens("你好你好") > LocalLlmWire.estimateTokens("abcdabcd"))
    }

    @Test fun truncateToTokensHandlesZeroAndSurrogates() {
        assertEquals("", LocalLlmWire.truncateToTokens("abc", 0, false))
        assertEquals("", LocalLlmWire.truncateToTokens("", 5, true))
        assertEquals("ef", LocalLlmWire.truncateToTokens("abcdef", 1, true).takeLast(2))
        val tail = LocalLlmWire.truncateToTokens("a😀b😀", 2, true)
        assertEquals(tail, String(tail.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test fun buildPromptRejectsTinyBudgetsWithoutEnlarging() {
        val messages = buildJsonArray { add(msg("user", "hi")) }
        for (budget in listOf(1, 2, 0, -5)) {
            val plan = LocalLlmWire.buildPrompt(messages, budget)
            assertTrue("budget=$budget", plan is LocalLlmWire.PromptPlan.Error)
            assertTrue((plan as LocalLlmWire.PromptPlan.Error).message.contains("提示词预算不足"))
        }
    }

    @Test fun buildPromptCapsBudgetAtMaxPromptTokens() {
        val huge = "word ".repeat(5000)
        val plan = LocalLlmWire.buildPrompt(userArray(huge), 3000)
        assertTrue(plan is LocalLlmWire.PromptPlan.Ok)
        plan as LocalLlmWire.PromptPlan.Ok
        assertTrue(plan.promptTokens <= LocalLlmWire.MAX_PROMPT_TOKENS)
        assertTrue(plan.prompt.contains("…"))
    }

    @Test fun buildPromptTruncatesSystemSegmentKeepingHeadAndMarker() {
        val system = "SYSTEM-HEAD " + "s".repeat(4000) + " SYSTEM-TAIL"
        val messages = buildJsonArray {
            add(msg("system", system))
            add(msg("user", "hi"))
        }
        val plan = LocalLlmWire.buildPrompt(messages, 600)
        assertTrue(plan is LocalLlmWire.PromptPlan.Ok)
        plan as LocalLlmWire.PromptPlan.Ok
        assertTrue(plan.promptTokens <= 600)
        val sysPart = plan.prompt.substringAfter("<|im_start|>system\n").substringBefore("<|im_end|>")
        assertTrue(sysPart.startsWith("SYSTEM-HEAD "))
        assertTrue(sysPart.endsWith("…[truncated]"))
        assertFalse(sysPart.contains("SYSTEM-TAIL"))
    }

    // ---------- wire: responses ----------

    @Test fun sseEventsSequenceAndChunks() {
        val events = LocalLlmWire.sseEvents("chatcmpl-test", "m.gguf", 100L, "你好世界", 5, 4, false)
        assertEquals(1 + LocalLlmWire.splitContent("你好世界").size + 1, events.size)
        for (event in events) {
            assertTrue(event.startsWith("data: "))
            assertTrue(event.endsWith("\n\n"))
            val obj = parseJson(event.removePrefix("data: ").trim())
            assertEquals("chat.completion.chunk", obj["object"]!!.jsonPrimitive.content)
            assertEquals("chatcmpl-test", obj["id"]!!.jsonPrimitive.content)
            assertEquals("m.gguf", obj["model"]!!.jsonPrimitive.content)
            assertEquals("100", obj["created"]!!.jsonPrimitive.content)
        }
        val first = parseJson(events.first().removePrefix("data: ").trim())
        val firstDelta = first["choices"]!!.jsonArray[0].jsonObject["delta"]!!.jsonObject
        assertEquals("assistant", firstDelta["role"]!!.jsonPrimitive.content)
        assertEquals("", firstDelta["content"]!!.jsonPrimitive.content)
        val content = StringBuilder()
        for (event in events.drop(1).dropLast(1)) {
            val delta = parseJson(event.removePrefix("data: ").trim())["choices"]!!.jsonArray[0].jsonObject["delta"]!!.jsonObject
            content.append((delta["content"] as? JsonPrimitive)?.content ?: "")
        }
        assertEquals("你好世界", content.toString())
        val lastChoice = parseJson(events.last().removePrefix("data: ").trim())["choices"]!!.jsonArray[0].jsonObject
        assertEquals("stop", lastChoice["finish_reason"]!!.jsonPrimitive.content)
        assertEquals(0, lastChoice["delta"]!!.jsonObject.size)
    }

    @Test fun sseEventsIncludeUsageAddsTrailingUsageChunk() {
        val events = LocalLlmWire.sseEvents("chatcmpl-u", "m.gguf", 100L, "hi", 5, 2, true)
        val last = parseJson(events.last().removePrefix("data: ").trim())
        assertEquals(0, last["choices"]!!.jsonArray.size)
        val usage = last["usage"]!!.jsonObject
        assertEquals(5, usage["prompt_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, usage["completion_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(7, usage["total_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals("data: [DONE]\n\n", LocalLlmWire.sseDone())
    }

    @Test fun splitContentKeepsSurrogatePairsWhole() {
        assertEquals(emptyList<String>(), LocalLlmWire.splitContent(""))
        assertEquals(listOf("😀", "😀"), LocalLlmWire.splitContent("😀😀", 1))
        assertEquals(listOf("abcd", "ef"), LocalLlmWire.splitContent("abcdef", 4))
    }

    @Test fun completionModelsAndErrorBodies() {
        val body = parseJson(LocalLlmWire.completionBody("chatcmpl-1", "m.gguf", 42L, "answer", 7, 3))
        assertEquals("chat.completion", body["object"]!!.jsonPrimitive.content)
        val choice = body["choices"]!!.jsonArray[0].jsonObject
        assertEquals("stop", choice["finish_reason"]!!.jsonPrimitive.content)
        val message = choice["message"]!!.jsonObject
        assertEquals("assistant", message["role"]!!.jsonPrimitive.content)
        assertEquals("answer", message["content"]!!.jsonPrimitive.content)
        assertEquals(10, body["usage"]!!.jsonObject["total_tokens"]!!.jsonPrimitive.content.toInt())

        val models = parseJson(LocalLlmWire.modelsBody("m.gguf", 99L))
        assertEquals("list", models["object"]!!.jsonPrimitive.content)
        assertEquals("m.gguf", models["data"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(0, parseJson(LocalLlmWire.modelsBody(null, 99L))["data"]!!.jsonArray.size)

        val error = parseJson(LocalLlmWire.errorBody("boom"))
        assertEquals("boom", error["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        assertTrue(error["error"]!!.jsonObject["code"] is JsonNull)
    }

    @Test fun completionIdLooksLikeOpenAiId() {
        val id = LocalLlmWire.completionId(1_700_000_000_000L)
        assertTrue(id.startsWith("chatcmpl-"))
        assertTrue(id.length > 12)
    }

    // ---------- server ----------

    private val authToken = "test-token-0123456789"
    private val jsonMedia = "application/json".toMediaType()

    private fun withServer(
        model: String? = "m.gguf",
        token: String = authToken,
        generate: (String, Int, Float) -> LocalLlmOutcome = { _, _, _ -> LocalLlmOutcome.Ok("hello", 3) },
        requestDeadlineMs: Long = 10_000,
        block: (Int, LocalLlmServer) -> Unit,
    ) {
        val server = LocalLlmServer(
            token = { token },
            model = { model },
            generate = generate,
            clock = { 1_700_000_000_000L },
            requestDeadlineMs = requestDeadlineMs,
        )
        val port = server.start(0)
        try {
            block(port, server)
        } finally {
            server.stop()
        }
    }

    private fun get(port: Int, path: String, token: String? = authToken): Response {
        val builder = Request.Builder().url("http://127.0.0.1:$port$path")
        if (token != null) builder.header("Authorization", "Bearer $token")
        return client.newCall(builder.build()).execute()
    }

    private fun post(port: Int, path: String, body: String, token: String? = authToken): Response {
        val builder = Request.Builder().url("http://127.0.0.1:$port$path")
        if (token != null) builder.header("Authorization", "Bearer $token")
        return client.newCall(builder.post(body.toRequestBody(jsonMedia)).build()).execute()
    }

    @Test fun rejectsMissingOrWrongToken() {
        withServer { port, _ ->
            get(port, "/v1/models", token = null).use { resp ->
                assertEquals(401, resp.code)
                assertEquals("Bearer", resp.header("WWW-Authenticate"))
                assertTrue(resp.body!!.string().contains("unauthorized"))
            }
            get(port, "/v1/models", token = "wrong-token-000000000").use { resp ->
                assertEquals(401, resp.code)
            }
            get(port, "/v1/models").use { resp ->
                assertEquals(200, resp.code)
                assertEquals("*", resp.header("Access-Control-Allow-Origin"))
            }
        }
    }

    @Test fun optionsPreflightNeedsNoToken() {
        withServer { port, _ ->
            val request = Request.Builder().url("http://127.0.0.1:$port/v1/chat/completions").method("OPTIONS", null).build()
            client.newCall(request).execute().use { resp ->
                assertEquals(204, resp.code)
                assertEquals("*", resp.header("Access-Control-Allow-Origin"))
                assertTrue(resp.header("Access-Control-Allow-Headers")!!.contains("authorization"))
                assertNull(resp.header("Content-Type"))
            }
        }
    }

    @Test fun modelsEndpointReflectsLoadedModel() {
        withServer { port, _ ->
            get(port, "/v1/models").use { resp ->
                assertEquals(200, resp.code)
                val body = parseJson(resp.body!!.string())
                assertEquals(1, body["data"]!!.jsonArray.size)
                assertEquals("m.gguf", body["data"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
            }
        }
        withServer(model = null) { port, _ ->
            get(port, "/v1/models").use { resp ->
                assertEquals(200, resp.code)
                assertEquals(0, parseJson(resp.body!!.string())["data"]!!.jsonArray.size)
            }
        }
    }

    @Test fun nonStreamChatCompletion() {
        withServer { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"stream":false}""").use { resp ->
                assertEquals(200, resp.code)
                val body = parseJson(resp.body!!.string())
                assertEquals("chat.completion", body["object"]!!.jsonPrimitive.content)
                val choice = body["choices"]!!.jsonArray[0].jsonObject
                assertEquals("hello", choice["message"]!!.jsonObject["content"]!!.jsonPrimitive.content)
                assertEquals("stop", choice["finish_reason"]!!.jsonPrimitive.content)
                val usage = body["usage"]!!.jsonObject
                assertEquals(3, usage["completion_tokens"]!!.jsonPrimitive.content.toInt())
                assertTrue(usage["prompt_tokens"]!!.jsonPrimitive.content.toInt() > 0)
            }
        }
    }

    @Test fun streamChatCompletionSendsSseAndDone() {
        withServer(generate = { _, _, _ -> LocalLlmOutcome.Ok("你好世界", 4) }) { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"stream":true}""").use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.header("Content-Type")!!.contains("text/event-stream"))
                val events = resp.body!!.string().split("\n\n").filter { it.isNotBlank() }
                assertEquals("data: [DONE]", events.last())
                val content = StringBuilder()
                var finish: String? = null
                for (event in events.dropLast(1)) {
                    val obj = parseJson(event.removePrefix("data: "))
                    val choice = obj["choices"]!!.jsonArray[0].jsonObject
                    val delta = choice["delta"]!!.jsonObject
                    content.append((delta["content"] as? JsonPrimitive)?.content ?: "")
                    val fr = choice["finish_reason"]
                    if (fr is JsonPrimitive) finish = fr.content
                }
                assertEquals("你好世界", content.toString())
                assertEquals("stop", finish)
            }
        }
    }

    @Test fun streamIncludeUsageAppendsUsageChunk() {
        withServer { port, _ ->
            val body = """{"messages":[{"role":"user","content":"hi"}],"stream":true,"stream_options":{"include_usage":true}}"""
            post(port, "/v1/chat/completions", body).use { resp ->
                assertEquals(200, resp.code)
                val events = resp.body!!.string().split("\n\n").filter { it.isNotBlank() }
                assertEquals("data: [DONE]", events.last())
                val usageEvent = parseJson(events[events.size - 2].removePrefix("data: "))
                assertEquals(0, usageEvent["choices"]!!.jsonArray.size)
                assertEquals(3, usageEvent["usage"]!!.jsonObject["completion_tokens"]!!.jsonPrimitive.content.toInt())
            }
        }
    }

    @Test fun clampsMaxTokensAndDefaults() {
        var capturedTokens = -1
        var capturedTemp = -1f
        withServer(generate = { _, maxTokens, temperature ->
            capturedTokens = maxTokens
            capturedTemp = temperature
            LocalLlmOutcome.Ok("ok", 1)
        }) { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"max_tokens":99999}""").use { resp ->
                assertEquals(200, resp.code)
            }
        }
        assertEquals(512, capturedTokens)
        assertEquals(0.7f, capturedTemp, 0.0001f)
        withServer(generate = { _, maxTokens, _ ->
            capturedTokens = maxTokens
            LocalLlmOutcome.Ok("ok", 1)
        }) { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}]}""").use { resp ->
                assertEquals(200, resp.code)
            }
        }
        assertEquals(256, capturedTokens)
    }

    @Test fun validatesRequestBody() {
        withServer { port, _ ->
            post(port, "/v1/chat/completions", "{oops").use { resp ->
                assertEquals(400, resp.code)
                assertTrue(resp.body!!.string().contains("JSON"))
            }
            post(port, "/v1/chat/completions", """{"messages":[]}""").use { resp ->
                assertEquals(400, resp.code)
                assertTrue(resp.body!!.string().contains("messages"))
            }
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"temperature":3}""").use { resp ->
                assertEquals(400, resp.code)
                assertTrue(resp.body!!.string().contains("temperature"))
            }
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"n":2}""").use { resp ->
                assertEquals(400, resp.code)
                assertTrue(resp.body!!.string().contains("n=1"))
            }
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"max_tokens":0}""").use { resp ->
                assertEquals(400, resp.code)
                assertTrue(resp.body!!.string().contains("max_tokens"))
            }
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":[{"type":"image_url"}]}]}""").use { resp ->
                assertEquals(400, resp.code)
                assertTrue(resp.body!!.string().contains("非文本"))
            }
        }
    }

    @Test fun returns503WhenNoModelLoaded() {
        withServer(model = null) { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}]}""").use { resp ->
                assertEquals(503, resp.code)
                assertTrue(resp.body!!.string().contains("llama_load"))
            }
        }
    }

    @Test fun propagatesGeneratorBusyFailure() {
        withServer(generate = { _, _, _ -> LocalLlmOutcome.Fail(429, "busy") }) { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}]}""").use { resp ->
                assertEquals(429, resp.code)
                assertTrue(resp.body!!.string().contains("busy"))
            }
        }
    }

    @Test fun ignoresToolsFieldAndUnsupportedMethodsAndPaths() {
        var prompts = 0
        withServer(generate = { _, _, _ ->
            prompts++
            LocalLlmOutcome.Ok("ok", 1)
        }) { port, _ ->
            val body = """{"messages":[{"role":"user","content":"hi"}],"tools":[{"type":"function","function":{"name":"x"}}]}"""
            post(port, "/v1/chat/completions", body).use { resp -> assertEquals(200, resp.code) }
            assertEquals(1, prompts)
            post(port, "/v1/embeddings", "{}").use { resp -> assertEquals(404, resp.code) }
            get(port, "/v1/chat/completions").use { resp -> assertEquals(405, resp.code) }
            post(port, "/v1/models", "{}").use { resp -> assertEquals(405, resp.code) }
        }
    }

    @Test fun stopClosesListener() {
        var boundPort = 0
        withServer { port, server ->
            boundPort = port
            assertTrue(server.isRunning)
            assertEquals(port, server.boundPort)
            server.stop()
            assertFalse(server.isRunning)
            assertEquals(0, server.boundPort)
        }
        var failed = false
        try {
            client.newCall(Request.Builder().url("http://127.0.0.1:$boundPort/v1/models").build()).execute().close()
        } catch (_: IOException) {
            failed = true
        }
        assertTrue(failed)
    }

    // ---------- raw socket framing ----------

    private fun readStatusLine(socket: Socket): String {
        val input = socket.getInputStream()
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) break
            if (b == '\r'.code) {
                val next = input.read()
                if (next == '\n'.code || next < 0) break
                sb.append('\r').append(next.toChar())
            } else {
                sb.append(b.toChar())
            }
        }
        return sb.toString()
    }

    private fun rawExchange(port: Int, writes: List<Pair<String, Long>>): Pair<Int, String> {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            for ((text, delayMs) in writes) {
                if (delayMs > 0) Thread.sleep(delayMs)
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            val line = readStatusLine(socket)
            val code = line.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            return code to line
        }
    }

    private fun rawStatus(port: Int, request: String): Int = rawExchange(port, listOf(request to 0L)).first

    @Test fun rejectsRequestHeadOver64Kb() {
        withServer { port, _ ->
            val request = "GET /v1/models HTTP/1.1\r\nX-A: " + "a".repeat(70_000) + "\r\n\r\n"
            assertEquals(400, rawStatus(port, request))
        }
    }

    @Test fun rejectsDuplicateContentLength() {
        withServer { port, _ ->
            val request = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Content-Length: 5\r\n" +
                "Content-Length: 0\r\n\r\n"
            assertEquals(400, rawStatus(port, request))
        }
    }

    @Test fun rejectsTransferEncoding() {
        withServer { port, _ ->
            val chunked = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n"
            assertEquals(400, rawStatus(port, chunked))
            val both = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Content-Length: 0\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n"
            assertEquals(400, rawStatus(port, both))
        }
    }

    @Test fun rejectsOversizedContentLengthWith413() {
        withServer { port, _ ->
            val request = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Content-Length: 3000000\r\n\r\n"
            assertEquals(413, rawStatus(port, request))
        }
    }

    @Test fun acceptsFragmentedRequestWrites() {
        withServer { port, _ ->
            val body = """{"messages":[{"role":"user","content":"hi"}]}"""
            val head = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Authorization: Bearer $authToken\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n"
            val split = body.length / 2
            val code = rawExchange(
                port,
                listOf((head + body.substring(0, split)) to 0L, body.substring(split) to 50L),
            ).first
            assertEquals(200, code)
        }
    }

    // ---------- server lifecycle ----------

    // ---------- finish_reason + request deadline (R80③ review fixes) ----------

    @Test fun wireReportsLengthFinishReason() {
        val body = parseJson(LocalLlmWire.completionBody("chatcmpl-l", "m.gguf", 42L, "cut", 7, 3, "length"))
        assertEquals("length", body["choices"]!!.jsonArray[0].jsonObject["finish_reason"]!!.jsonPrimitive.content)
        val events = LocalLlmWire.sseEvents("chatcmpl-l", "m.gguf", 100L, "hi", 5, 2, false, "length")
        val lastChoice = parseJson(events.last().removePrefix("data: ").trim())["choices"]!!.jsonArray[0].jsonObject
        assertEquals("length", lastChoice["finish_reason"]!!.jsonPrimitive.content)
    }

    @Test fun serverPropagatesLengthFinishReason() {
        withServer(generate = { _, _, _ -> LocalLlmOutcome.Ok("truncated", 512, "length") }) { port, _ ->
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}]}""").use { resp ->
                assertEquals(200, resp.code)
                val choice = parseJson(resp.body!!.string())["choices"]!!.jsonArray[0].jsonObject
                assertEquals("length", choice["finish_reason"]!!.jsonPrimitive.content)
            }
            post(port, "/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}],"stream":true}""").use { resp ->
                val events = resp.body!!.string().split("\n\n").filter { it.isNotBlank() }
                val finish = parseJson(events[events.size - 2].removePrefix("data: "))["choices"]!!.jsonArray[0].jsonObject
                assertEquals("length", finish["finish_reason"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test fun unauthorizedRequestIsRejectedBeforeBodyIsRead() {
        withServer { port, _ ->
            // Head only, no body bytes at all: a server that read the body first
            // would block here and the 5s read timeout in rawExchange would fire.
            val request = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Content-Length: 10\r\n\r\n"
            assertEquals(401, rawStatus(port, request))
        }
    }

    @Test fun slowBodyIsReapedAfterRequestDeadline() {
        withServer(requestDeadlineMs = 400) { port, _ ->
            val request = "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Authorization: Bearer $authToken\r\n" +
                "Content-Length: 10\r\n\r\n"
            val started = System.nanoTime()
            assertEquals(408, rawStatus(port, request))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("elapsed=$elapsedMs", elapsedMs in 100..5000)
        }
    }

    @Test fun slowHeadIsRejectedAfterRequestDeadline() {
        withServer(requestDeadlineMs = 400) { port, _ ->
            assertEquals(408, rawStatus(port, "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1\r\n"))
        }
    }

    @Test fun stopIsIdempotent() {
        val server = LocalLlmServer(
            token = { authToken },
            model = { "m.gguf" },
            generate = { _, _, _ -> LocalLlmOutcome.Ok("hello", 3) },
            clock = { 1_700_000_000_000L },
        )
        server.start(0)
        assertTrue(server.isRunning)
        server.stop()
        assertFalse(server.isRunning)
        server.stop()
        assertFalse(server.isRunning)
        assertEquals(0, server.boundPort)
    }

    @Test fun restartServesAgainAfterStop() {
        val server = LocalLlmServer(
            token = { authToken },
            model = { "m.gguf" },
            generate = { _, _, _ -> LocalLlmOutcome.Ok("hello", 3) },
            clock = { 1_700_000_000_000L },
        )
        val firstPort = server.start(0)
        try {
            assertTrue(firstPort > 0)
            get(firstPort, "/v1/models").use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body!!.string().contains("m.gguf"))
            }
            server.stop()
            assertFalse(server.isRunning)
            val secondPort = server.start(0)
            try {
                assertTrue(secondPort > 0)
                assertTrue(server.isRunning)
                get(secondPort, "/v1/models").use { resp ->
                    assertEquals(200, resp.code)
                    assertTrue(resp.body!!.string().contains("m.gguf"))
                }
            } finally {
                server.stop()
            }
        } finally {
            server.stop()
        }
    }
}
