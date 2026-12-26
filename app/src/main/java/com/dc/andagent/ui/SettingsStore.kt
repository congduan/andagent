package com.dc.andagent.ui

import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Settings persisted in SharedPreferences.
 *
 * No active endpoint, model ID or API key is compiled into this store: they are loaded
 * at runtime from `Download/config.json` on the device (see
 * [reloadExternalConfig]). If that file is missing, the fields stay empty and
 * must be filled in through the Settings panel.
 */
class SettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("andagent_settings", Context.MODE_PRIVATE)

    companion object {
        private const val TAG = "SettingsStore"
        const val CONFIG_FILE_NAME = "config.json"
        private const val CONFIG_SIG_KEY = "external_config_sig"

        /**
         * config.json 的导入决策（纯函数，便于单测）：
         *  - "skip"  文件内容与上次导入一致 → 保持 App 内已保存的设置（不再每次 getSettings 覆盖）
         *  - "adopt" 升级后首次运行（无签名记录）但本机已有用户设置 → 只记录签名，不覆盖用户设置
         *  - "import" 全新安装（本机无设置）或 config.json 内容确实被改动 → 按文件导入
         */
        internal fun configImportDecision(storedSig: String?, newSig: String, hasSavedSettings: Boolean): String = when {
            storedSig == newSig -> "skip"
            storedSig == null && hasSavedSettings -> "adopt"
            else -> "import"
        }

        private const val DEFAULT_BASE_URL = ""
        private const val DEFAULT_API_KEY = ""
        private const val DEFAULT_MODEL = ""
        private val CONFIG_FIELDS = mapOf(
            "baseUrl" to "base_url",
            "apiKey" to "api_key",
            "model" to "model",
            "visionMode" to "vision_mode",
            "systemPrompt" to "system_prompt",
            "transcribeModel" to "transcribe_model",
            "transcribeBaseUrl" to "transcribe_base_url",
            "ttsBaseUrl" to "tts_base_url",
            "ttsModel" to "tts_model",
            "ttsVoice" to "tts_voice",
        )

        const val DEFAULT_SYSTEM_PROMPT =
            "你是 AndAgent，一个运行在 Android 手机上的智能助手。\n" +
                "回答使用简体中文，简洁、直接、可执行；需要数据时先调用工具，不要编造。\n" +
                "可用工具覆盖：设备/存储/相册状态、日历（calendar_*）、闹钟与计时器、电池、Wi-Fi、剪贴板、本地通知、已安装应用。\n" +
                "网络搜索：web_search（无需 key）/ web_read（读网页正文）；问时效性问题先用搜索。\n" +
                "截屏/录屏：优先 screen_capture / screen_record（已授权 MediaProjection 时全自动）；" +
                "未授权时说明需要用户在系统弹窗中点一次「立即开始」。\n" +
                "SSH 运维：凭据用 credential=nickname 引用本机加密保存的凭据（密码永不在对话中传递，也不要向用户索要密码）；" +
                "ssh_connect 首次连接需确认主机指纹，ssh_exec 执行命令，破坏性命令（rm -rf、systemctl restart、mkfs 等）会请求确认。\n" +
                "写入类操作（日历新增/删除）执行前先向用户说明将要修改的内容。\n" +
                "本地 VPN：vpn_start / vpn_stop / vpn_status 控制 DNS 层广告拦截（纯应用权限，只接管 DNS，不影响正常上网；不做全量 TCP 中继，非 DNS 流量不经本 VPN）；" +
                "vpn_traffic 统计全机分应用流量；vpn_split 按应用分流；vpn_hosts 管理拦截域名；vpn_diag 查看 DNS 日志与导出 pcap。" +
                "流量分析闭环：vpn_diag(action=pcap) 返回的加密 path 可直接传给 pcap_summary/pcap_dns/pcap_http 自动解密解析（无需明文导出）；" +
                "DNS 日志始终含域名，pcap 默认元数据只含五元组/长度，需要 pcap 报文载荷才 payload_capture=true；重启 vpn_start 会清空上次会话日志，先分析现有证据；" +
                "DNS 日志无法归因到具体 App（App 归因只能参考 vpn_traffic 时间窗排行）。"
    }

    init {
        reloadExternalConfig()
    }

    /**
     * Import settings from `Download/config.json`. Supported keys: baseUrl,
     * apiKey, model, systemPrompt (all optional).
     *
     * 语义（修复「App 内设置被外部 config.json 回退」）：
     *  - 首次安装（本机无任何模型设置）→ 导入 config.json 作为初始配置；
     *  - config.json 内容发生改变（按 sha256 签名判断）→ 重新导入，保留「改文件即生效」的能力；
     *  - config.json 未变 → 不再重复导入，App 内保存的设置（如自定义模型）不会被覆盖；
     *  - 老版本升级首启（无签名记录但本机已有设置）→ 只记录签名，不覆盖当前用户设置。
     * Missing/unreadable/invalid files are ignored without failing startup.
     */
    fun reloadExternalConfig(): Boolean {
        val raw = readConfigFile()
        if (raw == null) {
            Log.w(TAG, "No readable $CONFIG_FILE_NAME in Download/ or app external files")
            return false
        }
        val config = runCatching { JSONObject(raw) }.getOrElse {
            Log.w(TAG, "Invalid JSON in $CONFIG_FILE_NAME: ${it.javaClass.simpleName}")
            return false
        }
        val sig = sha256Hex(raw)
        val hasSaved = !prefs.getString("base_url", null).isNullOrBlank() || !prefs.getString("model", null).isNullOrBlank()
        when (configImportDecision(prefs.getString(CONFIG_SIG_KEY, null), sig, hasSaved)) {
            "skip", "adopt" -> {
                if (prefs.getString(CONFIG_SIG_KEY, null) != sig) {
                    prefs.edit().putString(CONFIG_SIG_KEY, sig).apply()
                }
                return false
            }
        }
        val editor = prefs.edit()
        var changed = 0
        for ((key, prefKey) in CONFIG_FIELDS) {
            if (!config.has(key)) continue
            val value = config.optString(key, "")
            if (prefs.getString(prefKey, null) != value) {
                editor.putString(prefKey, value)
                changed++
            }
        }
        editor.putString(CONFIG_SIG_KEY, sig)
        editor.apply()
        if (changed > 0) {
            Log.i(TAG, "Imported $changed settings from $CONFIG_FILE_NAME")
        }
        return true
    }

    private fun sha256Hex(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /**
     * Prefer the public Downloads directory (user-editable). Modern Android
     * may deny direct File access there, so fall back to MediaStore and then to
     * the app's private external files dir, which needs no storage permission.
     */
    private fun readConfigFile(): String? {
        listOf(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), CONFIG_FILE_NAME),
            File("/sdcard/Download", CONFIG_FILE_NAME),
            File("/storage/emulated/0/Download", CONFIG_FILE_NAME),
        ).forEach { file ->
            if (runCatching { file.isFile && file.canRead() }.getOrDefault(false)) {
                runCatching { file.readText() }.getOrNull()?.let { return it }
            }
        }
        readFromMediaStore()?.let { return it }
        return appContext.getExternalFilesDir(null)?.let { dir ->
            val file = File(dir, CONFIG_FILE_NAME)
            if (file.isFile) runCatching { file.readText() }.getOrNull() else null
        }
    }

    private fun readFromMediaStore(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val cursor = runCatching {
            appContext.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(CONFIG_FILE_NAME),
                null,
            )
        }.getOrNull() ?: return null
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            val id = it.getLong(it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            val itemUri = ContentUris.withAppendedId(collection, id)
            runCatching {
                appContext.contentResolver.openInputStream(itemUri)?.bufferedReader()?.use { reader -> reader.readText() }
            }.getOrNull()
        }
    }

    var baseUrl: String
        get() = prefs.getString("base_url", DEFAULT_BASE_URL)!!
        set(value) = prefs.edit().putString("base_url", value).apply()

    var apiKey: String
        get() = prefs.getString("api_key", DEFAULT_API_KEY)!!
        set(value) = prefs.edit().putString("api_key", value).apply()

    var model: String
        get() = prefs.getString("model", DEFAULT_MODEL)!!
        set(value) = prefs.edit().putString("model", value).apply()

    /**
     * R151: 原子写回 model/baseUrl/apiKey 三元组——同一个 Editor 一次提交。
     * 供 model_switch 切换使用：并发下不会出现「新端点配旧 key」的撕裂组合
     * （逐字段 setter 是三次独立 edit/apply 提交）。[synchronized] 同实例内串行。
     */
    @Synchronized
    fun applyModelTriple(model: String, baseUrl: String, apiKey: String) {
        prefs.edit()
            .putString("model", model)
            .putString("base_url", baseUrl)
            .putString("api_key", apiKey)
            .apply()
    }

    /**
     * R151: 三元组原子快照——一次 `prefs.all` 取同一份内存快照，避免三次独立 getter
     * 之间被 [applyModelTriple] 插入而读到「新 model + 旧 key」的撕裂组合。
     */
    @Synchronized
    fun modelTriple(): Triple<String, String, String> {
        val all = prefs.all
        val model = (all["model"] as? String) ?: DEFAULT_MODEL
        val baseUrl = (all["base_url"] as? String) ?: DEFAULT_BASE_URL
        val apiKey = (all["api_key"] as? String) ?: DEFAULT_API_KEY
        return Triple(model, baseUrl, apiKey)
    }

    /** 图片输入模式："auto"（按模型名探测）| "on" | "off"。 */
    var visionMode: String
        get() = prefs.getString("vision_mode", "auto")!!
        set(value) = prefs.edit().putString("vision_mode", value).apply()

    var systemPrompt: String
        get() = prefs.getString("system_prompt", DEFAULT_SYSTEM_PROMPT)!!
        set(value) = prefs.edit().putString("system_prompt", value).apply()

    /** R25: WebView 远程调试（release 包下用户在设置页显式开启才持久化）。 */
    var devtoolsDebugging: Boolean
        get() = prefs.getBoolean("devtools_debugging", false)
        set(value) = prefs.edit().putBoolean("devtools_debugging", value).apply()

    /** 语音转写（STT）：模型 id，如 whisper-1 / glm-asr / fun-asr；空 = whisper-1 兼容默认。 */
    var transcribeModel: String
        get() = prefs.getString("transcribe_model", "")!!
        set(value) = prefs.edit().putString("transcribe_model", value).apply()

    /** 语音转写端点：缺省跟随 baseUrl（同 host 的 /audio/transcriptions）。 */
    var transcribeBaseUrl: String
        get() = prefs.getString("transcribe_base_url", "")!!
        set(value) = prefs.edit().putString("transcribe_base_url", value).apply()

    /** 语音合成（TTS）：端点 + 模型（OpenAI 兼容 /audio/speech）。 */
    var ttsBaseUrl: String
        get() = prefs.getString("tts_base_url", "")!!
        set(value) = prefs.edit().putString("tts_base_url", value).apply()

    var ttsModel: String
        get() = prefs.getString("tts_model", "")!!
        set(value) = prefs.edit().putString("tts_model", value).apply()

    var ttsVoice: String
        get() = prefs.getString("tts_voice", "")!!
        set(value) = prefs.edit().putString("tts_voice", value).apply()
}
