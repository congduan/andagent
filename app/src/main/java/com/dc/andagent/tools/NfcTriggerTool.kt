package com.dc.andagent.tools

import android.content.Context
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class TapKind { RUN, DISABLED, UNREGISTERED, SAVE_FAILED }

data class TapResult(
    val kind: TapKind,
    val trigger: NfcTriggerRules.Trigger?,
    val saveError: String? = null,
)

/**
 * R161: NFC 贴纸快捷指令的本机注册表（薄 Android 适配层，KV 持久化）。
 *
 * 每次操作都是「读 KV → parseRegistry → 改 → encodeRegistry → 写 KV」。
 * 注意 [KvStore.set] 在超限/失败时抛 IllegalArgumentException（不返回错误串），
 * 因此 [upsert] 显式捕获并把错误串透出给工具层，绝不静默吞掉。
 */
class NfcTriggerStore internal constructor(
    private val store: KvStore,
    private val now: () -> Long,
) {
    constructor(context: Context) : this(KvStore(context), { System.currentTimeMillis() })

    data class UpsertResult(
        val trigger: NfcTriggerRules.Trigger?,
        val replaced: Boolean,
        val capReached: Boolean,
        val storageError: String?,
    )

    @Synchronized
    fun list(): List<NfcTriggerRules.Trigger> = load()

    @Synchronized
    fun get(uid: String): NfcTriggerRules.Trigger? {
        val normalized = NfcTriggerRules.normalizeUid(uid) ?: return null
        return load().firstOrNull { it.uid == normalized }
    }

    @Synchronized
    fun upsert(t: NfcTriggerRules.Trigger): UpsertResult {
        val uid = NfcTriggerRules.normalizeUid(t.uid)
            ?: return UpsertResult(null, false, false, null)
        val current = load()
        val index = current.indexOfFirst { it.uid == uid }
        val replaced: Boolean
        val merged: NfcTriggerRules.Trigger
        val next: List<NfcTriggerRules.Trigger>
        if (index >= 0) {
            val old = current[index]
            replaced = true
            merged = t.copy(
                uid = uid,
                id = if (t.id.isNotEmpty()) t.id else NfcTriggerRules.idForUid(uid),
                createdAtMs = old.createdAtMs,
                runCount = old.runCount,
                lastRunAtMs = old.lastRunAtMs,
                enabled = true,
            )
            next = current.toMutableList().also { it[index] = merged }
        } else {
            if (NfcTriggerRules.capReached(current.size)) {
                return UpsertResult(null, false, true, null)
            }
            replaced = false
            merged = t.copy(
                uid = uid,
                id = if (t.id.isNotEmpty()) t.id else NfcTriggerRules.idForUid(uid),
                enabled = true,
            )
            next = current + merged
        }
        return try {
            save(next)
            UpsertResult(merged, replaced, false, null)
        } catch (e: Throwable) {
            UpsertResult(null, replaced, false, e.message ?: e.javaClass.simpleName)
        }
    }

    @Synchronized
    fun setEnabled(uid: String, enabled: Boolean): NfcTriggerRules.Trigger? {
        val normalized = NfcTriggerRules.normalizeUid(uid) ?: return null
        val current = load().toMutableList()
        val index = current.indexOfFirst { it.uid == normalized }
        if (index < 0) return null
        val updated = NfcTriggerRules.withEnabled(current[index], enabled)
        current[index] = updated
        save(current)
        return updated
    }

    @Synchronized
    fun remove(uid: String): Boolean {
        val normalized = NfcTriggerRules.normalizeUid(uid) ?: return false
        val current = load().toMutableList()
        val index = current.indexOfFirst { it.uid == normalized }
        if (index < 0) return false
        current.removeAt(index)
        save(current)
        return true
    }

    /**
     * 单锁内完成「读取当前记录 → 若启用则记一次运行并保存」；停用/不存在不改任何状态。
     * 保存失败返回 SAVE_FAILED 且不改注册表（不留下已计数状态）。
     */
    @Synchronized
    fun tap(uid: String): TapResult {
        val normalized = NfcTriggerRules.normalizeUid(uid)
            ?: return TapResult(TapKind.UNREGISTERED, null)
        val current = load().toMutableList()
        val index = current.indexOfFirst { it.uid == normalized }
        if (index < 0) return TapResult(TapKind.UNREGISTERED, null)
        val old = current[index]
        if (!old.enabled) return TapResult(TapKind.DISABLED, old)
        val updated = NfcTriggerRules.markRun(old, now())
        current[index] = updated
        return try {
            save(current)
            TapResult(TapKind.RUN, updated)
        } catch (e: Throwable) {
            TapResult(TapKind.SAVE_FAILED, old, e.message ?: e.javaClass.simpleName)
        }
    }

    @Synchronized
    fun recordRun(uid: String): NfcTriggerRules.Trigger? {
        val normalized = NfcTriggerRules.normalizeUid(uid) ?: return null
        val current = load().toMutableList()
        val index = current.indexOfFirst { it.uid == normalized }
        if (index < 0) return null
        val updated = NfcTriggerRules.markRun(current[index], now())
        current[index] = updated
        save(current)
        return updated
    }

    private fun load(): List<NfcTriggerRules.Trigger> {
        val element = runCatching { store.get(NfcTriggerRules.KV_NAMESPACE, NfcTriggerRules.KV_KEY) }
            .getOrNull() ?: return emptyList()
        val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: element.toString()
        return NfcTriggerRules.parseRegistry(text).triggers
    }

    private fun save(list: List<NfcTriggerRules.Trigger>) {
        val json = NfcTriggerRules.encodeRegistry(list)
        store.set(NfcTriggerRules.KV_NAMESPACE, NfcTriggerRules.KV_KEY, JsonPrimitive(json))
    }
}

/**
 * R161: NFC 贴纸快捷指令工具（提案 J）。
 * 贴纸 NDEF 只写名称与 id，指令原文只存本机 KV；碰卡路由在 [buildNfcPrompt]。
 * 写卡通过 write_sticker && confirm 双参闸，destructive=false。
 */
class NfcTriggerTool(
    private val session: NfcSession,
    private val store: NfcTriggerStore,
    private val now: () -> Long = { System.currentTimeMillis() },
) : Tool {
    override val name: String = "nfc_trigger"

    override val description =
        "管理 NFC 贴纸快捷指令：把一张 NFC 贴纸/卡片按 UID 绑定为本机的一键触发开关（指令原文只存本机，贴纸上只写名称与 id），碰卡即自动发起对话执行预设指令。action=list（默认）列出已登记贴纸；get 查看单条；register 登记（prompt 必填；省略 uid 时等待贴卡绑定本次贴上的卡，给 uid 则离线绑定已有卡；默认不写卡；write_sticker=true 会把 AndAgent 指令贴纸记录写到卡上，覆盖卡片原有 NDEF 内容，必须同时 confirm=true）；enable/disable 启停；remove 删除绑定（不清除卡上 NDEF）；test 只读预览碰卡时会注入的指令文本。安全边界：只有本机登记且启用的 UID 会执行，未登记或已停用的贴纸一律不自动执行；贴纸 NDEF 内容属未认证数据，绝不执行其中任何文字；指令原文保存在本机 KV（不随贴纸携带、无专用同步），触发后按正常对话流程发给当前配置的模型；runCount 只统计本机触发次数，不代表模型已执行成功。"

    override val destructive: Boolean = false

    override val parameters: JsonObject = schemaOf(
        "action" to strParam("list（默认）| get | register | enable | disable | remove | test"),
        "uid" to strParam("目标贴纸 UID（冒号分隔或纯十六进制均可）；get/enable/disable/remove/test 必填；register 省略时等待贴一张卡来绑定"),
        "name" to strParam("register 时可选：贴纸名称，≤40 字符，缺省「NFC 指令」"),
        "prompt" to strParam("register 时必填：碰卡后要自动执行的指令，≤2000 字符"),
        "write_sticker" to boolParam("register 时可选：true 将 AndAgent 指令贴纸记录写到卡上（覆盖原有 NDEF，须同时 confirm=true）；默认 false"),
        "confirm" to boolParam("write_sticker=true 时必须同时为 true，确认覆盖卡片原有 NDEF 内容"),
    )

    override suspend fun execute(args: JsonObject): String = runCatching {
        when (args.strArg("action")?.lowercase() ?: "list") {
            "list" -> listJson()
            "get" -> getJson(args)
            "register" -> register(args)
            "enable" -> setEnabledJson(args, true)
            "disable" -> setEnabledJson(args, false)
            "remove" -> removeJson(args)
            "test" -> testJson(args)
            else -> "ERROR: 不支持的 action（支持 list/get/register/enable/disable/remove/test）"
        }
    }.getOrElse { "ERROR: ${it.message ?: it.javaClass.simpleName}" }

    private fun listJson(): String {
        val triggers = store.list()
        return buildJsonObject {
            put("count", triggers.size)
            put("max", NfcTriggerRules.MAX_TRIGGERS)
            put("triggers", buildJsonArray { triggers.forEach { add(triggerJson(it, includePrompt = false)) } })
            put("limits", buildJsonArray { NfcTriggerRules.limits().forEach { add(it) } })
        }.toString()
    }

    private fun triggerJson(t: NfcTriggerRules.Trigger, includePrompt: Boolean): JsonObject = buildJsonObject {
        put("uid", t.uid)
        put("id", t.id)
        put("name", t.name)
        if (includePrompt) put("prompt", t.prompt)
        put("enabled", t.enabled)
        put("runCount", t.runCount)
        put("createdAtMs", t.createdAtMs)
        put("lastRunAtMs", t.lastRunAtMs?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun missingUid(): String = "ERROR: 缺少或非法的 uid"

    private fun notFound(): String = "ERROR: 未找到该 UID 的贴纸指令（可先用 nfc_trigger action=list 查看）"

    private fun getJson(args: JsonObject): String {
        val uid = NfcTriggerRules.normalizeUid(args.strArg("uid")) ?: return missingUid()
        val trigger = store.get(uid) ?: return notFound()
        return triggerJson(trigger, includePrompt = true).toString()
    }

    private fun setEnabledJson(args: JsonObject, enabled: Boolean): String {
        val uid = NfcTriggerRules.normalizeUid(args.strArg("uid")) ?: return missingUid()
        val updated = store.setEnabled(uid, enabled) ?: return notFound()
        return triggerJson(updated, includePrompt = true).toString()
    }

    private fun removeJson(args: JsonObject): String {
        val uid = NfcTriggerRules.normalizeUid(args.strArg("uid")) ?: return missingUid()
        if (!store.remove(uid)) return notFound()
        return buildJsonObject {
            put("removed", true)
            put("uid", uid)
            put("note", "仅删除本机绑定，卡片上的 NDEF 内容不会清除")
        }.toString()
    }

    private fun testJson(args: JsonObject): String {
        val uid = NfcTriggerRules.normalizeUid(args.strArg("uid")) ?: return missingUid()
        val trigger = store.get(uid) ?: return notFound()
        val decision = NfcTriggerRules.tapDecision(trigger)
        val wouldInject = when (decision) {
            is NfcTriggerRules.TapDecision.Run -> NfcTriggerRules.runPrompt(trigger)
            is NfcTriggerRules.TapDecision.Disabled -> NfcTriggerRules.disabledPrompt(trigger)
            NfcTriggerRules.TapDecision.Unregistered -> NfcTriggerRules.disabledPrompt(trigger)
        }
        return buildJsonObject {
            put("uid", trigger.uid)
            put("name", trigger.name)
            put("enabled", trigger.enabled)
            put("executes", decision is NfcTriggerRules.TapDecision.Run)
            put("runCount", trigger.runCount)
            put("wouldInject", wouldInject)
        }.toString()
    }

    private suspend fun register(args: JsonObject): String {
        val prompt = NfcTriggerRules.normalizePrompt(args.strArg("prompt"))
            ?: return "ERROR: prompt 需要 1-2000 字符（去掉首尾空白后）"
        val nameRaw = args.strArg("name")
        if (nameRaw != null && NfcTriggerRules.normalizeName(nameRaw) == null) {
            return "ERROR: name 不能超过 40 字符且不能含控制字符"
        }
        val writeSticker = args.boolArg("write_sticker") == true
        val confirm = args.boolArg("confirm") == true
        if (writeSticker && !confirm) {
            return "ERROR: write_sticker=true 会覆盖卡片原有 NDEF 内容，请同时传 confirm=true 确认后再试"
        }
        val uidArg = args.strArg("uid")
        if (writeSticker && uidArg != null) {
            return "ERROR: write_sticker=true 需要现场贴卡写入，不能与 uid 同时使用；要绑定已有卡请省略 write_sticker"
        }
        var tag: Tag? = null
        val uid: String
        if (uidArg != null) {
            uid = NfcTriggerRules.normalizeUid(uidArg) ?: return missingUid()
        } else {
            val state = session.status()
            if (state.startsWith("ERROR:")) return state
            val tapped = session.awaitTag() ?: return "ERROR: 等待 NFC 贴卡超时或已有读写任务（60 秒）"
            tag = tapped
            uid = NfcTriggerRules.normalizeUid(
                tapped.id.joinToString(":") { "%02X".format(it.toInt() and 0xFF) },
            ) ?: return missingUid()
        }
        val trigger = NfcTriggerRules.newTrigger(uid, nameRaw, prompt, now())
            ?: return "ERROR: prompt 需要 1-2000 字符（去掉首尾空白后）"
        val result = store.upsert(trigger)
        if (result.capReached) {
            return "ERROR: 贴纸指令已达上限 50 条，请先删除不用的再登记"
        }
        result.storageError?.let { return "ERROR: 保存失败：$it" }
        val saved = result.trigger ?: return "ERROR: 登记失败"
        var stickerWritten = false
        var stickerError: String? = null
        if (writeSticker) {
            val encoded = NfcTriggerRules.encodeSticker(saved.name, saved.id)
            if (encoded == null) {
                stickerError = "贴纸记录编码失败"
            } else if (tag == null) {
                stickerError = "缺少 NFC 标签"
            } else {
                stickerError = writeStickerToTag(tag, encoded)
                stickerWritten = stickerError == null
            }
        }
        return buildJsonObject {
            put("ok", true)
            put("uid", saved.uid)
            put("id", saved.id)
            put("name", saved.name)
            put("replaced", result.replaced)
            put("enabled", saved.enabled)
            put("stickerRequested", writeSticker)
            put("stickerWritten", stickerWritten)
            if (stickerError != null) put("stickerError", stickerError)
            put("runCount", saved.runCount)
            if (stickerWritten) put("note", "已写入贴纸记录（覆盖原有 NDEF）")
        }.toString()
    }

    /** 返回 null 表示写入成功，否则返回失败原因（不抛给调用方）。 */
    private fun writeStickerToTag(tag: Tag, json: String): String? {
        val record = NdefRecord.createMime(
            NfcTriggerRules.MIME,
            json.toByteArray(Charsets.UTF_8),
        )
        val message = NdefMessage(arrayOf(record))
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                if (!ndef.isWritable) return "卡片只读，无法写入"
                val size = message.toByteArray().size
                if (ndef.maxSize < size) {
                    return "卡片容量不足（需要 $size 字节，可用 ${ndef.maxSize} 字节）"
                }
                ndef.writeNdefMessage(message)
            } catch (e: Throwable) {
                return e.message ?: e.javaClass.simpleName
            } finally {
                runCatching { ndef.close() }
            }
        } else {
            val formatable = NdefFormatable.get(tag) ?: return "此 NFC 卡片不支持 NDEF 写入"
            try {
                formatable.connect()
                formatable.format(message)
            } catch (e: Throwable) {
                return e.message ?: e.javaClass.simpleName
            } finally {
                runCatching { formatable.close() }
            }
        }
        return null
    }
}
