package com.dc.andagent.llama

import android.content.Context
import com.dc.andagent.tools.Tool
import com.dc.andagent.tools.intArg
import com.dc.andagent.tools.intParam
import com.dc.andagent.tools.schemaOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom

val LOCAL_SERVER_TOOLS = listOf("llama_server_start", "llama_server_stop", "llama_server_status")

/**
 * R80③: loopback OpenAI-compatible endpoint backed by the bundled llama.cpp
 * model. Same loopback + Bearer-token model as the reverse MCP server
 * (`mcp_server_start`), and likewise gated behind user confirmation.
 */
class LocalLlmServerTool(private val context: Context, override val name: String) : Tool {
    override val destructive: Boolean = name == "llama_server_start"
    override val description: String = when (name) {
        "llama_server_start" ->
            "启动本机 OpenAI 兼容端点（仅监听 127.0.0.1，需 Bearer token）：GET /v1/models 与 POST /v1/chat/completions（支持 stream SSE；SSE 在整段生成完成后分片下发，不是逐 token 流式）。请求里的 tools/tool_choice 被忽略（0.5B 不支持工具调用），非文本 content 返回 400，max_tokens 上限 512（超出夹紧），历史消息按约 1500 token 预算丢弃较早消息，单连接读取总时限 10 秒。finish_reason 按生成 token 数判定：达到 max_tokens 报 length，其余报 stop（上下文写满或解码中断无法与自然结束区分）。返回 baseUrl/apiKey，填到设置→模型的自定义端点即可让前端走本地模型；应用进程结束端点即停。需用户确认。"
        "llama_server_stop" -> "停止本机 OpenAI 兼容端点（LocalLlmServer）。"
        else -> "查看本机 OpenAI 兼容端点状态（running/port/baseUrl/apiKey/已加载模型）。"
    }
    override val parameters = when (name) {
        "llama_server_start" -> schemaOf("port" to intParam("本地端口，1024..65535，默认 8766"))
        else -> schemaOf()
    }

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        runCatching {
            when (name) {
                "llama_server_start" -> LlamaServerHost.start(context, args.intArg("port") ?: LocalLlmWire.DEFAULT_PORT)
                "llama_server_stop" -> LlamaServerHost.stop(context)
                else -> LlamaServerHost.status(context)
            }
        }.getOrElse { "ERROR: ${it.message ?: it.javaClass.simpleName}" }
    }
}

/**
 * Process-wide owner of the local endpoint (one llama.cpp context → one server).
 * Token is persisted per app install (never logged/committed); the listener dies
 * with the app process.
 */
internal object LlamaServerHost {
    @Volatile private var server: LocalLlmServer? = null
    @Volatile private var port: Int = LocalLlmWire.DEFAULT_PORT

    private fun prefs(context: Context) = context.getSharedPreferences("llm_local_server", Context.MODE_PRIVATE)

    @Synchronized
    private fun token(context: Context): String {
        val p = prefs(context)
        p.getString("token", null)?.takeIf { TOKEN_PATTERN.matches(it) }?.let { return it }
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        p.edit().putString("token", token).apply()
        return token
    }

    private val TOKEN_PATTERN = Regex("^[0-9a-f]{48}$")

    @Synchronized fun start(context: Context, requestedPort: Int): String {
        require(requestedPort in 1024..65535) { "端口需在 1024-65535" }
        server?.stop()
        server = null
        val created = LocalLlmServer(
            token = { token(context) },
            model = { LlamaTool.loadedModelName() },
            generate = { prompt, maxTokens, temperature -> LlamaTool.serverGenerate(prompt, maxTokens, temperature) },
        )
        port = created.start(requestedPort)
        server = created
        return status(context)
    }

    @Synchronized fun stop(context: Context): String {
        server?.stop()
        server = null
        return status(context)
    }

    fun status(context: Context): String {
        val running = server?.isRunning == true
        val activePort = if (running) (server?.boundPort ?: port) else port
        return buildJsonObject {
            put("running", running)
            put("port", activePort)
            put("baseUrl", "http://127.0.0.1:$activePort/v1")
            put("apiKey", token(context))
            put("model", LlamaTool.loadedModelName() ?: "")
            put("sseMode", "post-generation-chunked")
            put("maxTokensCap", LocalLlmWire.MAX_TOKENS_CAP)
            put("promptTokenBudget", LocalLlmWire.MAX_PROMPT_TOKENS)
            put("hint", "设置→模型→自定义端点：baseUrl 填 baseUrl，API Key 填 apiKey；仅监听 127.0.0.1，应用进程结束即停；设置→本地模型 可选三档路由（云端/本地/断网自动回落），本地路由会自动使用本端点。")
        }.toString()
    }
}
