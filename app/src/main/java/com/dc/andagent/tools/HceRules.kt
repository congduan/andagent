package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * 合规演示级 HCE 静态 APDU 应答规则（纯 JVM，不依赖 Android）。
 * 只做参数/JSON 校验、规则编码解码、静态前缀/全等匹配与本地模拟；坏输入返回 error 字符串。
 */
data class Rule(
    val match: String,
    val matchMode: String,
    val response: String,
    val sw: String,
)

data class Parsed(
    val action: String = HceRules.ACTION_STATUS,
    val rulesRaw: String? = null,
    val apdu: String? = null,
    val rules: List<Rule> = emptyList(),
    val error: String? = null,
)

data class SimResult(
    val source: String,
    val ruleIndex: Int?,
    val dataHex: String,
    val sw: String,
    val responseHex: String,
)

object HceRules {
    const val PREFS_NAME = "hce_demo"
    const val PREFS_KEY = "rules"
    const val MAX_RULES = 16
    const val MAX_JSON_BYTES = 8192
    const val MATCH_MIN_BYTES = 2
    const val APDU_MIN_BYTES = 4
    const val MATCH_MAX_BYTES = 261
    const val RESPONSE_MAX_BYTES = 256

    const val AID_HEX = "F0010203040506"
    const val LEGACY_IDENTIFIER_HEX = "414E444147454E54"
    const val SW_OK = "9000"
    const val SW_NOT_FOUND = "6A82"

    const val ACTION_STATUS = "status"
    const val ACTION_SET = "set"
    const val ACTION_CLEAR = "clear"
    const val ACTION_TEST = "test"

    private val ACTIONS = setOf(ACTION_STATUS, ACTION_SET, ACTION_CLEAR, ACTION_TEST)
    private val RULE_KEYS = setOf("match", "matchMode", "response", "sw")
    private val JSON_NUMBER = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")
    private const val JSON_STRUCT = "{}[]:,"

    /* ----------------------------- parseArgs ---------------------------- */

    private class ArgValue(val provided: Boolean, val value: String?)

    private fun readArg(raw: JsonElement?, label: String): Pair<ArgValue, String?> {
        if (raw == null || raw is JsonNull) return ArgValue(false, null) to null
        val p = raw as? JsonPrimitive
        if (p == null || !p.isString) return ArgValue(true, null) to "ERROR: $label 需为字符串"
        return ArgValue(true, p.content) to null
    }

    fun parseArgs(actionRaw: JsonElement?, rulesRaw: JsonElement?, apduRaw: JsonElement?): Parsed {
        var action = ACTION_STATUS
        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return Parsed(error = "ERROR: action 需为字符串 status|set|clear|test")
            }
            val a = p.content.trim()
            if (a !in ACTIONS) {
                return Parsed(error = "ERROR: action 仅支持 status|set|clear|test")
            }
            action = a
        }

        val (rulesArg, rulesErr) = readArg(rulesRaw, "rules")
        if (rulesErr != null) return Parsed(action = action, error = rulesErr)
        val (apduArg, apduErr) = readArg(apduRaw, "apdu")
        if (apduErr != null) return Parsed(action = action, error = apduErr)

        val rulesText = if (rulesArg.provided) rulesArg.value else null
        val apduText = if (apduArg.provided) apduArg.value else null

        when (action) {
            ACTION_SET -> {
                if (apduArg.provided) return Parsed(action = action, error = "ERROR: action=set 不接受 apdu")
                if (!rulesArg.provided) return Parsed(action = action, error = "ERROR: action=set 缺少 rules")
            }
            ACTION_TEST -> {
                if (rulesArg.provided) return Parsed(action = action, error = "ERROR: action=test 不接受 rules")
                if (!apduArg.provided) return Parsed(action = action, error = "ERROR: action=test 缺少 apdu")
            }
            else -> {
                if (rulesArg.provided) return Parsed(action = action, error = "ERROR: action=$action 不接受 rules")
                if (apduArg.provided) return Parsed(action = action, error = "ERROR: action=$action 不接受 apdu")
            }
        }

        return Parsed(
            action = action,
            rulesRaw = rulesText,
            apdu = apduText,
            error = null,
        )
    }

    /* --------------------------- hex helpers ---------------------------- */

    private fun isHexChar(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    fun normalizeHex(s: String): String? {
        val stripped = s.filter { !it.isWhitespace() }
        if (stripped.any { !isHexChar(it) }) return null
        if (stripped.length % 2 != 0) return null
        return stripped.uppercase(Locale.ROOT)
    }

    private fun normalizeHexChecked(raw: String): Pair<String?, String?> {
        val stripped = raw.filter { !it.isWhitespace() }
        if (stripped.any { !isHexChar(it) }) return null to "不是合法十六进制"
        if (stripped.length % 2 != 0) return null to "长度必须为偶数"
        return stripped.uppercase(Locale.ROOT) to null
    }

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_DIGITS[v ushr 4])
            sb.append(HEX_DIGITS[v and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        if (hex.isEmpty()) return ByteArray(0)
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** 校验待模拟 APDU：返回 (归一化 hex, 错误消息)，两者恰有一个非空。 */
    fun validateApdu(raw: String): Pair<String?, String?> {
        val stripped = raw.filter { !it.isWhitespace() }
        if (stripped.isEmpty()) return null to "ERROR: apdu 不能为空"
        if (stripped.any { !isHexChar(it) }) return null to "ERROR: apdu 不是合法十六进制"
        if (stripped.length % 2 != 0) return null to "ERROR: apdu 十六进制长度必须为偶数"
        val normalized = stripped.uppercase(Locale.ROOT)
        val bytes = normalized.length / 2
        if (bytes < APDU_MIN_BYTES || bytes > MATCH_MAX_BYTES) {
            return null to "ERROR: apdu 字节数需在 $APDU_MIN_BYTES..$MATCH_MAX_BYTES 之间"
        }
        return normalized to null
    }

    /* --------------------------- rules parsing -------------------------- */

    private fun hasStrictJsonTokens(text: String): Boolean {
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c == '"' -> {
                    i++
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (ch == '"') break
                        if (ch.code < 0x20) return false
                        i++
                    }
                    if (i >= n) return false
                    i++
                }
                c == ' ' || c == '\t' || c == '\n' || c == '\r' || c in JSON_STRUCT -> i++
                else -> {
                    val start = i
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '"' || ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch in JSON_STRUCT) break
                        i++
                    }
                    val token = text.substring(start, i)
                    if (!JSON_NUMBER.matches(token) && token != "true" && token != "false" && token != "null") return false
                }
            }
        }
        return true
    }

    private fun parseJsonRoot(raw: String): JsonElement? {
        if (!hasStrictJsonTokens(raw)) return null
        return runCatching { Json.parseToJsonElement(raw) }.getOrNull()
    }

    private fun fail(idx: Int, msg: String): Parsed =
        Parsed(error = "ERROR: 规则 $idx $msg")

    fun parseRulesJson(raw: String): Parsed {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) {
            return Parsed(error = "ERROR: rules JSON 超过 $MAX_JSON_BYTES 字节上限")
        }
        val root = parseJsonRoot(raw)
            ?: return Parsed(error = "ERROR: rules 不是合法 JSON 数组")
        if (root !is JsonArray) return Parsed(error = "ERROR: rules 必须是 JSON 数组")
        if (root.isEmpty()) return Parsed(error = "ERROR: rules 不能为空数组（清空请用 action=clear）")
        if (root.size > MAX_RULES) {
            return Parsed(error = "ERROR: rules 规则数量超过上限 $MAX_RULES 条")
        }

        val rules = ArrayList<Rule>(root.size)
        val seen = HashMap<String, Int>()
        for ((i, node) in root.withIndex()) {
            val idx = i + 1
            val obj = node as? JsonObject ?: return fail(idx, "必须是 JSON 对象")
            for (key in obj.keys) {
                if (key !in RULE_KEYS) return fail(idx, "含未知键 $key")
            }

            val matchEl = obj["match"]
            if (!obj.containsKey("match")) return fail(idx, "缺少 match")
            val matchStr = stringField(matchEl) ?: return fail(idx, "的 match 必须是字符串")
            val (matchNorm, matchErr) = normalizeHexChecked(matchStr)
            if (matchErr != null) return fail(idx, "的 match $matchErr")
            if (matchNorm!!.isEmpty()) return fail(idx, "的 match 不能为空")
            val matchBytes = matchNorm.length / 2
            if (matchBytes < MATCH_MIN_BYTES || matchBytes > MATCH_MAX_BYTES) {
                return fail(idx, "的 match 字节数需在 $MATCH_MIN_BYTES..$MATCH_MAX_BYTES 之间")
            }

            val respEl = obj["response"]
            if (!obj.containsKey("response")) return fail(idx, "缺少 response")
            val respStr = stringField(respEl) ?: return fail(idx, "的 response 必须是字符串")
            val (respNorm, respErr) = normalizeHexChecked(respStr)
            if (respErr != null) return fail(idx, "的 response $respErr")
            val respBytes = respNorm!!.length / 2
            if (respBytes > RESPONSE_MAX_BYTES) {
                return fail(idx, "的 response 字节数不能超过 $RESPONSE_MAX_BYTES")
            }

            var swNorm = SW_OK
            if (obj.containsKey("sw")) {
                val swStr = stringField(obj["sw"]) ?: return fail(idx, "的 sw 必须是字符串")
                val (norm, err) = normalizeHexChecked(swStr)
                if (err != null) return fail(idx, "的 sw $err")
                if (norm!!.length != 4) return fail(idx, "的 sw 必须为 2 字节（4 位十六进制）")
                swNorm = norm
            }

            var mode = "prefix"
            if (obj.containsKey("matchMode")) {
                val modeStr = stringField(obj["matchMode"]) ?: return fail(idx, "的 matchMode 必须是字符串")
                if (modeStr != "prefix" && modeStr != "exact") {
                    return fail(idx, "的 matchMode 仅支持 prefix 或 exact")
                }
                mode = modeStr
            }

            val dupKey = "$mode|$matchNorm"
            val prev = seen[dupKey]
            if (prev != null) {
                return fail(idx, "与规则 $prev 重复（matchMode 与 match 相同）")
            }
            seen[dupKey] = idx
            rules.add(Rule(match = matchNorm, matchMode = mode, response = respNorm, sw = swNorm))
        }
        return Parsed(rules = rules, error = null)
    }

    private fun stringField(el: JsonElement?): String? {
        val p = el as? JsonPrimitive ?: return null
        if (!p.isString) return null
        return p.content
    }

    /* ------------------------- encode / decode -------------------------- */

    fun encodeRules(rules: List<Rule>): String {
        val json = buildJsonArray {
            for (rule in rules) {
                add(buildJsonObject {
                    put("match", rule.match)
                    put("matchMode", rule.matchMode)
                    put("response", rule.response)
                    put("sw", rule.sw)
                })
            }
        }.toString()
        if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) {
            return "ERROR: 规则 JSON 超过 $MAX_JSON_BYTES 字节上限"
        }
        return json
    }

    fun decodeRules(raw: String?): List<Rule>? {
        if (raw == null) return null
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return null
        val root = parseJsonRoot(raw) as? JsonArray ?: return null
        if (root.isEmpty()) return emptyList()
        val parsed = parseRulesJson(raw)
        return if (parsed.error == null) parsed.rules else null
    }

    /* ----------------------------- matching ----------------------------- */

    fun matchRule(rules: List<Rule>, apduHex: String): Int? {
        var bestIndex: Int? = null
        var bestLength = -1
        for ((i, rule) in rules.withIndex()) {
            val hit = if (rule.matchMode == "exact") {
                apduHex == rule.match
            } else {
                apduHex.startsWith(rule.match)
            }
            if (!hit) continue
            val len = rule.match.length
            if (len > bestLength) {
                bestLength = len
                bestIndex = i
            }
        }
        return bestIndex
    }

    fun legacyResponse(apduHex: String): Pair<String, String> {
        val apdu = hexToBytes(apduHex)
        if (apdu.size < 4) return "" to SW_NOT_FOUND
        if (isSelectAid(apdu)) return LEGACY_IDENTIFIER_HEX to SW_OK
        if ((apdu[1].toInt() and 0xFF) == 0x00) return LEGACY_IDENTIFIER_HEX to SW_OK
        return "" to SW_NOT_FOUND
    }

    private fun isSelectAid(apdu: ByteArray): Boolean {
        if ((apdu[0].toInt() and 0xFF) != 0x00 || (apdu[1].toInt() and 0xFF) != 0xA4 ||
            (apdu[2].toInt() and 0xFF) != 0x04
        ) return false
        val aid = hexToBytes(AID_HEX)
        for (i in aid.indices) {
            val at = 5 + i
            if (at >= apdu.size || apdu[at] != aid[i]) return false
        }
        return true
    }

    fun simulate(rules: List<Rule>, apduHex: String): SimResult {
        if (rules.isEmpty()) {
            val (data, sw) = legacyResponse(apduHex)
            return SimResult("legacy", null, data, sw, data + sw)
        }
        if (hexToBytes(apduHex).size < APDU_MIN_BYTES) {
            return SimResult("none", null, "", SW_NOT_FOUND, SW_NOT_FOUND)
        }
        val idx = matchRule(rules, apduHex)
        if (idx != null) {
            val rule = rules[idx]
            return SimResult("rule", idx, rule.response, rule.sw, rule.response + rule.sw)
        }
        return SimResult("none", null, "", SW_NOT_FOUND, SW_NOT_FOUND)
    }

    /* ------------------------------ limits ------------------------------ */

    val LIMITS: List<String> = listOf(
        "只能被 ISO-DEP 读卡器按 APDU 访问，AID 固定 F0010203040506（安装时静态注册，不能增改 AID），无法模拟 MIFARE Classic 等非 ISO-DEP 卡，也无法设置或伪造卡片 UID（由系统分配）。",
        "只做单条 APDU 的静态前缀/全等匹配并返回固定数据，不支持加密认证、密钥、多轮状态机、链式响应或写卡，不能用于模拟银行卡、公交卡、门禁系统或任何真实支付/门禁凭证。",
        "规则存在本机 SharedPreferences（hce_demo/rules，最多 16 条、JSON 不超过 8KB），无规则或规则损坏时回退内置 legacy 应答（SELECT AID 或第二字节（INS）为 00 返回 ANDAGENT+9000，其余 6A82）。",
        "规则非空时 SELECT AID 本身也按规则表匹配，若规则未覆盖 SELECT 命令读卡器会直接收到 6A82；匹配是按入站 APDU 字节的前缀/全等静态判断，不解析 ISO 7816 语义。",
        "响应数据最长 256 字节、SW 固定 2 字节，不支持扩展长度 APDU 的分段；Android 单次 APDU 响应上限由系统/读卡器决定。",
        "部分机型没有 HCE 硬件/系统不支持或 NFC 关闭时无法被读卡器访问（status 的 hceSupported/nfcEnabled 只反映查询瞬间），能否被唤起还取决于读卡器选择的 AID 与系统默认支付应用设置。",
        "仅用于测试自己拥有或开发中的读卡器/系统（合规演示），不得用于未授权的门禁、支付或身份凭证；工具只写本机规则、不联网、不落其他文件、不发起 NFC 读写。",
    )

    private const val HEX_DIGITS = "0123456789ABCDEF"
}
