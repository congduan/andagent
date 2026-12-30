package com.dc.andagent.tools

import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 合规演示级 HCE 静态 APDU 应答规则工具（非破坏性）。
 * 只读写本机 SharedPreferences 中的静态规则，不做网络/文件/NFC 读写。
 */
class HceDemoTool(private val context: Context) : Tool {
    override val name = "hce_demo"
    override val destructive = false

    override val description = "合规演示级 HCE 静态 APDU 应答规则（仅用于测试自己拥有或开发中的读卡器/系统）：Android HCE 仅在 ISO-DEP 读卡器按 APDU 访问时工作，AID 固定 F0010203040506（安装时静态注册，不能增改），不能模拟 MIFARE Classic 等非 ISO-DEP 卡，也不能设置或伪造卡片 UID。action=status（默认）返回 hceSupported、nfcEnabled、aid、service、ruleCount、rules（每项含 match/matchMode/response/sw）、legacyFallback（ruleCount=0 时为 true）、channel（prefs=hce_demo、key=rules）、guide 与 limits；action=set 需要 rules（JSON 数组字符串，1..16 条，每项结构为 {match, matchMode, response, sw}：match 为 2..261 字节十六进制，matchMode 为 prefix 或 exact（默认 prefix，大小写敏感），response 为 0..256 字节十六进制（可为空串，只回状态字），sw 为 2 字节十六进制（默认 9000）），保存后返回 saved=true、action=set、ruleCount、rules、channel、note、guide 与 limits；action=clear 清空规则并回退内置 legacy 应答，返回 cleared=true、ruleCount=0、legacyFallback=true、channel、guide 与 limits；action=test 需要 apdu（十六进制字符串，可含空白与大小写，字节数 4..261），本地模拟一条入站 APDU，返回 action=test、apdu、ruleCount、matched（命中规则下标，0 起，或 null；guide 中按 1 起编号展示）、source（rule/legacy/none）、dataHex、sw、responseHex、responseBytes（响应数据字节数，不含 2 字节 SW）、guide 与 limits。匹配规则：按入站 APDU 字节前缀（prefix）或全等（exact）做静态判断，不解析 ISO 7816 语义；多条命中取 match 字节长度最长者，长度相同取列表靠前者。无规则或规则损坏时回退内置 legacy 应答：SELECT AID（00 A4 04 且偏移 5 起匹配 AID）或第二字节（INS）为 00 返回 ANDAGENT+9000，其余 6A82；规则非空时 SELECT AID 本身也按规则表匹配，未命中返回 6A82，若规则未覆盖 SELECT 命令读卡器会直接收到 6A82。规则保存在本机 SharedPreferences（hce_demo/rules，最多 16 条、JSON 不超过 8192 字节），不联网、不落其他文件、不发起 NFC 读写。错误路径：action 非法、缺少必需参数、跨动作混传参数、规则 JSON/字段非法或超限、apdu 非十六进制/奇数长度/字节数不在 4..261、保存失败均返回 ERROR 开头的中文错误且不虚报成功。合规边界：只做单条 APDU 的静态前缀/全等匹配并返回固定数据，不支持加密认证、密钥、多轮状态机、链式响应或写卡，不能用于模拟银行卡、公交卡、门禁系统或任何真实支付/门禁凭证，不得用于未授权的门禁、支付或身份凭证。"

    override val parameters = schemaOf(
        "action" to strParam("action：status（默认）查看 HCE 支持状态与已配置规则 | set 保存 1-16 条静态 APDU 应答规则 | clear 清空规则并回退 legacy 应答 | test 本地模拟一条 APDU 的匹配结果"),
        "rules" to strParam("action=set 时必填：规则 JSON 数组字符串，1-16 条，每项 {match,matchMode,response,sw}；match 为 2-261 字节十六进制，matchMode 为 prefix（默认）或 exact，response 为 0-256 字节十六进制，sw 为 2 字节十六进制（默认 9000）"),
        "apdu" to strParam("action=test 时必填：待模拟的入站 APDU 十六进制字符串（可含空白与大小写，字节数 4-261）"),
        required = emptyList(),
    )

    override suspend fun execute(args: JsonObject): String = try {
        executeInner(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "ERROR: ${e.message ?: e.javaClass.simpleName}"
    }

    private fun executeInner(args: JsonObject): String {
        val parsed = HceRules.parseArgs(args["action"], args["rules"], args["apdu"])
        if (parsed.error != null) return parsed.error
        return when (parsed.action) {
            HceRules.ACTION_SET -> setAction(parsed.rulesRaw ?: return "ERROR: action=set 缺少 rules")
            HceRules.ACTION_CLEAR -> clearAction()
            HceRules.ACTION_TEST -> testAction(parsed.apdu ?: return "ERROR: action=test 缺少 apdu")
            else -> statusAction()
        }
    }

    /* ------------------------------ status ------------------------------ */

    private fun statusAction(): String {
        val rules = HceDemoStore.read(context) ?: emptyList()
        val hceSupported = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)
        }.getOrDefault(false)
        val nfcEnabled = runCatching {
            NfcAdapter.getDefaultAdapter(context)?.isEnabled == true
        }.getOrDefault(false)
        return buildJsonObject {
            put("action", HceRules.ACTION_STATUS)
            put("hceSupported", hceSupported)
            put("nfcEnabled", nfcEnabled)
            put("aid", HceRules.AID_HEX)
            put("service", "com.dc.andagent.tools.AndagentHceService")
            put("ruleCount", rules.size)
            putRules(rules)
            put("legacyFallback", rules.isEmpty())
            putChannel()
            put("guide", guideStatus(rules.size))
            putLimits()
        }.toString()
    }

    /* -------------------------------- set ------------------------------- */

    private fun setAction(rawRules: String): String {
        val parsed = HceRules.parseRulesJson(rawRules)
        if (parsed.error != null) return parsed.error
        val rules = parsed.rules
        val encoded = HceRules.encodeRules(rules)
        if (encoded.startsWith("ERROR: ")) return encoded
        try {
            if (!HceDemoStore.write(context, encoded)) {
                return "ERROR: 保存 HCE 演示规则失败：commit 返回 false"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "ERROR: 保存 HCE 演示规则失败：${e.message ?: e.javaClass.simpleName}"
        }
        return buildJsonObject {
            put("saved", true)
            put("action", HceRules.ACTION_SET)
            put("ruleCount", rules.size)
            putRules(rules)
            putChannel()
            put("note", "规则已保存到本机；请用 action=test 本地模拟验证，或在读卡器应用上贴卡验证；规则非空时请确保规则覆盖 SELECT AID 命令。")
            put("guide", guideSet(rules.size))
            putLimits()
        }.toString()
    }

    /* ------------------------------- clear ------------------------------ */

    private fun clearAction(): String {
        try {
            if (!HceDemoStore.clear(context)) {
                return "ERROR: 清除 HCE 演示规则失败：commit 返回 false"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "ERROR: 清除 HCE 演示规则失败：${e.message ?: e.javaClass.simpleName}"
        }
        return buildJsonObject {
            put("action", HceRules.ACTION_CLEAR)
            put("cleared", true)
            put("ruleCount", 0)
            put("legacyFallback", true)
            putChannel()
            put("guide", "已清空 HCE 演示规则并回退内置 legacy 应答：SELECT AID 或第二字节（INS）为 00 返回 ANDAGENT+9000，其余返回 6A82。")
            putLimits()
        }.toString()
    }

    /* -------------------------------- test ------------------------------ */

    private fun testAction(rawApdu: String): String {
        val (normalized, apduError) = HceRules.validateApdu(rawApdu)
        if (apduError != null) return apduError
        val apduHex = normalized!!
        val rules = HceDemoStore.read(context) ?: emptyList()
        val sim = HceRules.simulate(rules, apduHex)
        val responseBytes = HceRules.hexToBytes(sim.dataHex).size
        return buildJsonObject {
            put("action", HceRules.ACTION_TEST)
            put("apdu", apduHex)
            put("ruleCount", rules.size)
            if (sim.ruleIndex == null) put("matched", JsonNull) else put("matched", JsonPrimitive(sim.ruleIndex))
            put("source", sim.source)
            put("dataHex", sim.dataHex)
            put("sw", sim.sw)
            put("responseHex", sim.responseHex)
            put("responseBytes", responseBytes)
            put("guide", guideTest(sim, rules.size))
            putLimits()
        }.toString()
    }

    /* ------------------------------ guides ------------------------------ */

    private fun guideStatus(ruleCount: Int): String =
        if (ruleCount == 0) {
            "当前未配置规则，HCE 服务回退内置 legacy 应答（SELECT AID 或第二字节（INS）为 00 返回 ANDAGENT+9000，其余 6A82）；可用 action=set 保存 1-16 条静态规则，再用 action=test 本地模拟验证。"
        } else {
            "当前已配置 $ruleCount 条静态规则：可用 action=test 传入 APDU 验证匹配结果；规则非空时 SELECT AID 也需规则覆盖，未命中返回 6A82；action=clear 可清空并回退 legacy 应答。"
        }

    private fun guideSet(ruleCount: Int): String =
        "已保存 $ruleCount 条规则：可用 action=test 传入 APDU 验证匹配结果；真实读卡器贴卡时请确认规则覆盖了 SELECT AID 命令，否则读卡器会直接收到 6A82；无规则或规则损坏会回退 legacy 应答。"

    private fun guideTest(sim: SimResult, ruleCount: Int): String = when (sim.source) {
        "rule" -> "命中规则 #${(sim.ruleIndex ?: 0) + 1}：返回规则配置的响应数据与状态字；可用 action=set 调整规则或 action=clear 回退 legacy 应答。"
        "legacy" -> "当前未配置规则（或规则损坏已回退 legacy）：按内置 legacy 应答返回；可用 action=set 配置静态规则。"
        else -> "规则已配置但该 APDU 未命中（共 $ruleCount 条）：返回 6A82；请检查 matchMode 与 match 前缀/全等，或补充规则；注意规则非空时 SELECT AID 也需要规则覆盖。"
    }
}

internal object HceDemoStore {
    fun read(context: Context): List<Rule>? {
        val raw = runCatching {
            context.getSharedPreferences(HceRules.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(HceRules.PREFS_KEY, null)
        }.getOrNull()
        return HceRules.decodeRules(raw)
    }

    fun write(context: Context, raw: String): Boolean =
        context.getSharedPreferences(HceRules.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(HceRules.PREFS_KEY, raw)
            .commit()

    fun clear(context: Context): Boolean =
        context.getSharedPreferences(HceRules.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(HceRules.PREFS_KEY)
            .commit()
}

private fun JsonObjectBuilder.putRules(rules: List<Rule>) {
    putJsonArray("rules") {
        for (rule in rules) {
            add(buildJsonObject {
                put("match", rule.match)
                put("matchMode", rule.matchMode)
                put("response", rule.response)
                put("sw", rule.sw)
            })
        }
    }
}

private fun JsonObjectBuilder.putChannel() {
    putJsonObject("channel") {
        put("prefs", HceRules.PREFS_NAME)
        put("key", HceRules.PREFS_KEY)
    }
}

private fun JsonObjectBuilder.putLimits() {
    putJsonArray("limits") {
        for (limit in HceRules.LIMITS) add(JsonPrimitive(limit))
    }
}
