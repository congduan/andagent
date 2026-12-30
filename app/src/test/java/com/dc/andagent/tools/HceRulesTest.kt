package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HceRulesTest {

    /* ------------------------------ helpers ----------------------------- */

    private fun str(v: String): JsonElement = JsonPrimitive(v)
    private fun num(v: Int): JsonElement = JsonPrimitive(v)
    private fun bool(v: Boolean): JsonElement = JsonPrimitive(v)

    private fun parse(
        action: JsonElement? = null,
        rules: JsonElement? = null,
        apdu: JsonElement? = null,
    ): Parsed = HceRules.parseArgs(action, rules, apdu)

    private fun rule(
        match: String = "00A4",
        mode: String = "prefix",
        response: String = "4142",
        sw: String = "9000",
    ): Rule = Rule(match, mode, response, sw)

    private fun ruleJson(
        match: String,
        mode: String? = null,
        response: String = "4142",
        sw: String? = null,
        extra: String = "",
    ): String {
        val parts = ArrayList<String>()
        parts.add("\"match\":\"$match\"")
        parts.add("\"response\":\"$response\"")
        if (mode != null) parts.add("\"matchMode\":\"$mode\"")
        if (sw != null) parts.add("\"sw\":\"$sw\"")
        if (extra.isNotEmpty()) parts.add(extra)
        return "{" + parts.joinToString(",") + "}"
    }

    private fun rulesJson(vararg items: String): String = "[" + items.joinToString(",") + "]"

    /* ----------------------------- parseArgs ---------------------------- */

    @Test fun parseArgsDefaultsToStatus() {
        val p = parse()
        assertEquals("status", p.action)
        assertNull(p.error)
        assertNull(p.rulesRaw)
        assertNull(p.apdu)
    }

    @Test fun parseArgsAllJsonNullTreatedAsMissing() {
        val p = parse(JsonNull, JsonNull, JsonNull)
        assertEquals("status", p.action)
        assertNull(p.error)
        assertNull(p.rulesRaw)
        assertNull(p.apdu)
    }

    @Test fun parseArgsActionTrimmed() {
        val p = parse(action = str("  status  "))
        assertEquals("status", p.action)
        assertNull(p.error)
    }

    @Test fun parseArgsRejectsNumericAction() {
        val p = parse(action = num(1))
        assertNotNull(p.error)
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseArgsRejectsBooleanAction() {
        val p = parse(action = bool(true))
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseArgsRejectsObjectAction() {
        val p = parse(action = JsonObject(emptyMap()))
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseArgsRejectsArrayAction() {
        val p = parse(action = JsonArray(emptyList()))
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseArgsRejectsUnknownActionString() {
        val p = parse(action = str("foo"))
        assertEquals("ERROR: action 仅支持 status|set|clear|test", p.error)
    }

    @Test fun parseArgsRejectsEmptyActionString() {
        val p = parse(action = str(""))
        assertEquals("ERROR: action 仅支持 status|set|clear|test", p.error)
    }

    @Test fun parseArgsActionIsCaseSensitive() {
        val p = parse(action = str("STATUS"))
        assertEquals("ERROR: action 仅支持 status|set|clear|test", p.error)
    }

    @Test fun parseArgsSetRequiresRules() {
        val p = parse(action = str("set"))
        assertEquals("ERROR: action=set 缺少 rules", p.error)
    }

    @Test fun parseArgsTestRequiresApdu() {
        val p = parse(action = str("test"))
        assertEquals("ERROR: action=test 缺少 apdu", p.error)
    }

    @Test fun parseArgsSetRejectsApdu() {
        val p = parse(action = str("set"), rules = str(rulesJson(ruleJson("00A4"))), apdu = str("00A40400"))
        assertEquals("ERROR: action=set 不接受 apdu", p.error)
    }

    @Test fun parseArgsTestRejectsRules() {
        val p = parse(action = str("test"), rules = str(rulesJson(ruleJson("00A4"))), apdu = str("00A40400"))
        assertEquals("ERROR: action=test 不接受 rules", p.error)
    }

    @Test fun parseArgsStatusRejectsRules() {
        val p = parse(action = str("status"), rules = str(rulesJson(ruleJson("00A4"))))
        assertEquals("ERROR: action=status 不接受 rules", p.error)
    }

    @Test fun parseArgsStatusRejectsApdu() {
        val p = parse(action = str("status"), apdu = str("00A40400"))
        assertEquals("ERROR: action=status 不接受 apdu", p.error)
    }

    @Test fun parseArgsClearRejectsRules() {
        val p = parse(action = str("clear"), rules = str(rulesJson(ruleJson("00A4"))))
        assertEquals("ERROR: action=clear 不接受 rules", p.error)
    }

    @Test fun parseArgsClearRejectsApdu() {
        val p = parse(action = str("clear"), apdu = str("00A40400"))
        assertEquals("ERROR: action=clear 不接受 apdu", p.error)
    }

    @Test fun parseArgsSetParsesRules() {
        val raw = rulesJson(ruleJson("00A4"))
        val p = parse(action = str("set"), rules = str(raw))
        assertEquals("set", p.action)
        assertEquals(raw, p.rulesRaw)
        assertNull(p.apdu)
        assertNull(p.error)
    }

    @Test fun parseArgsTestParsesApdu() {
        val p = parse(action = str("test"), apdu = str("00A40400"))
        assertEquals("test", p.action)
        assertNull(p.rulesRaw)
        assertEquals("00A40400", p.apdu)
        assertNull(p.error)
    }

    @Test fun parseArgsClearParses() {
        val p = parse(action = str("clear"))
        assertEquals("clear", p.action)
        assertNull(p.error)
    }

    @Test fun parseArgsRejectsNonStringRules() {
        val p = parse(action = str("set"), rules = num(12))
        assertNotNull(p.error)
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseArgsRejectsNonStringApdu() {
        val p = parse(action = str("test"), apdu = bool(false))
        assertNotNull(p.error)
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseArgsBlankRulesCountsAsProvided() {
        val p = parse(action = str("set"), rules = str("   "))
        assertEquals("set", p.action)
        assertEquals("   ", p.rulesRaw)
        assertNull(p.error)
    }

    @Test fun parseArgsBlankApduCountsAsProvided() {
        val p = parse(action = str("test"), apdu = str(""))
        assertEquals("test", p.action)
        assertEquals("", p.apdu)
        assertNull(p.error)
    }

    @Test fun parseArgsJsonNullActionWithRulesStillStatusAndRejectsRules() {
        val p = parse(action = JsonNull, rules = str(rulesJson(ruleJson("00A4"))))
        assertEquals("ERROR: action=status 不接受 rules", p.error)
    }

    /* --------------------------- parseRulesJson -------------------------- */

    @Test fun parseRulesSingleRuleDefaults() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4")))
        assertNull(p.error)
        assertEquals(1, p.rules.size)
        val r = p.rules[0]
        assertEquals("00A4", r.match)
        assertEquals("prefix", r.matchMode)
        assertEquals("4142", r.response)
        assertEquals("9000", r.sw)
    }

    @Test fun parseRulesMultipleRulesPreserveOrder() {
        val raw = rulesJson(ruleJson("00A4", response="01"), ruleJson("00B0", response="02"))
        val p = HceRules.parseRulesJson(raw)
        assertNull(p.error)
        assertEquals(2, p.rules.size)
        assertEquals("00A4", p.rules[0].match)
        assertEquals("00B0", p.rules[1].match)
    }

    @Test fun parseRulesExactMode() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A40400", mode = "exact")))
        assertNull(p.error)
        assertEquals("exact", p.rules[0].matchMode)
    }

    @Test fun parseRulesResponseEmptyAllowed() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", response = "")))
        assertNull(p.error)
        assertEquals("", p.rules[0].response)
    }

    @Test fun parseRulesNormalizesCaseAndWhitespace() {
        val raw = rulesJson(ruleJson(" 0a 0b ", mode = "exact", response = " ab cd ", sw = " 90 00 "))
        val p = HceRules.parseRulesJson(raw)
        assertNull(p.error)
        val r = p.rules[0]
        assertEquals("0A0B", r.match)
        assertEquals("ABCD", r.response)
        assertEquals("9000", r.sw)
    }

    @Test fun parseRulesRejectsNonArrayObject() {
        val p = HceRules.parseRulesJson("{\"match\":\"00A4\"}")
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseRulesRejectsSyntaxError() {
        val p = HceRules.parseRulesJson("[{")
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseRulesRejectsUnquotedLiteral() {
        val p = HceRules.parseRulesJson("[{match:00A4,response:4142}]")
        assertTrue(p.error!!.startsWith("ERROR: "))
    }

    @Test fun parseRulesRejectsEmptyArray() {
        val p = HceRules.parseRulesJson("[]")
        assertTrue(p.error!!.startsWith("ERROR: "))
        assertTrue(p.error!!.contains("action=clear"))
    }

    @Test fun parseRulesRejectsTooManyRules() {
        val items = (1..17).map { ruleJson("%04X".format(it)) }.toTypedArray()
        val p = HceRules.parseRulesJson(rulesJson(*items))
        assertTrue(p.error!!.startsWith("ERROR: "))
        assertTrue(p.error!!.contains("16"))
    }

    @Test fun parseRulesAllowsSixteenRules() {
        val items = (1..16).map { ruleJson("%04X".format(it)) }.toTypedArray()
        val p = HceRules.parseRulesJson(rulesJson(*items))
        assertNull(p.error)
        assertEquals(16, p.rules.size)
    }

    @Test fun parseRulesRejectsUnknownKey() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", extra = "\"foo\":\"bar\"")))
        assertTrue(p.error!!.startsWith("ERROR: "))
        assertTrue(p.error!!.contains("未知键"))
        assertTrue(p.error!!.contains("规则 1"))
    }

    @Test fun parseRulesRejectsMissingMatch() {
        val p = HceRules.parseRulesJson("[{\"response\":\"4142\"}]")
        assertTrue(p.error!!.startsWith("ERROR: "))
        assertTrue(p.error!!.contains("match"))
    }

    @Test fun parseRulesRejectsMissingResponse() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\"}]")
        assertTrue(p.error!!.startsWith("ERROR: "))
        assertTrue(p.error!!.contains("response"))
    }

    @Test fun parseRulesRejectsNumericMatch() {
        val p = HceRules.parseRulesJson("[{\"match\":123,\"response\":\"4142\"}]")
        assertTrue(p.error!!.contains("规则 1"))
        assertTrue(p.error!!.contains("match"))
    }

    @Test fun parseRulesRejectsNullMatch() {
        val p = HceRules.parseRulesJson("[{\"match\":null,\"response\":\"4142\"}]")
        assertTrue(p.error!!.contains("match"))
    }

    @Test fun parseRulesRejectsArrayMatch() {
        val p = HceRules.parseRulesJson("[{\"match\":[],\"response\":\"4142\"}]")
        assertTrue(p.error!!.contains("match"))
    }

    @Test fun parseRulesRejectsObjectMatch() {
        val p = HceRules.parseRulesJson("[{\"match\":{},\"response\":\"4142\"}]")
        assertTrue(p.error!!.contains("match"))
    }

    @Test fun parseRulesRejectsNumericResponse() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\",\"response\":1}]")
        assertTrue(p.error!!.contains("response"))
    }

    @Test fun parseRulesRejectsBooleanResponse() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\",\"response\":true}]")
        assertTrue(p.error!!.contains("response"))
    }

    @Test fun parseRulesRejectsNullSw() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\",\"response\":\"4142\",\"sw\":null}]")
        assertTrue(p.error!!.contains("sw"))
    }

    @Test fun parseRulesRejectsNumericSw() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\",\"response\":\"4142\",\"sw\":9000}]")
        assertTrue(p.error!!.contains("sw"))
    }

    @Test fun parseRulesRejectsNullMatchMode() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\",\"response\":\"4142\",\"matchMode\":null}]")
        assertTrue(p.error!!.contains("matchMode"))
    }

    @Test fun parseRulesRejectsBooleanMatchMode() {
        val p = HceRules.parseRulesJson("[{\"match\":\"00A4\",\"response\":\"4142\",\"matchMode\":true}]")
        assertTrue(p.error!!.contains("matchMode"))
    }

    @Test fun parseRulesRejectsNonHexMatch() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("ZZZZ")))
        assertEquals("ERROR: 规则 1 的 match 不是合法十六进制", p.error)
    }

    @Test fun parseRulesRejectsOddMatch() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("0A0")))
        assertTrue(p.error!!.contains("规则 1"))
        assertTrue(p.error!!.contains("match"))
        assertTrue(p.error!!.contains("偶数"))
    }

    @Test fun parseRulesRejectsOneByteMatch() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00")))
        assertTrue(p.error!!.contains("match"))
        assertTrue(p.error!!.contains("2..261"))
    }

    @Test fun parseRulesRejectsTooLongMatch() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("AB".repeat(262))))
        assertTrue(p.error!!.contains("match"))
        assertTrue(p.error!!.contains("2..261"))
    }

    @Test fun parseRulesRejectsEmptyMatch() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("")))
        assertTrue(p.error!!.contains("match"))
        assertTrue(p.error!!.contains("不能为空"))
    }

    @Test fun parseRulesRejectsNonHexResponse() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", response = "GG")))
        assertEquals("ERROR: 规则 1 的 response 不是合法十六进制", p.error)
    }

    @Test fun parseRulesRejectsOddResponse() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", response = "ABC")))
        assertTrue(p.error!!.contains("response"))
        assertTrue(p.error!!.contains("偶数"))
    }

    @Test fun parseRulesRejectsTooLongResponse() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", response = "AB".repeat(257))))
        assertTrue(p.error!!.contains("response"))
        assertTrue(p.error!!.contains("256"))
    }

    @Test fun parseRulesRejectsOneByteSw() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", sw = "90")))
        assertTrue(p.error!!.contains("sw"))
        assertTrue(p.error!!.contains("2 字节"))
    }

    @Test fun parseRulesRejectsThreeByteSw() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", sw = "900000")))
        assertTrue(p.error!!.contains("sw"))
    }

    @Test fun parseRulesRejectsNonHexSw() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", sw = "GGGG")))
        assertTrue(p.error!!.contains("sw"))
        assertTrue(p.error!!.contains("十六进制"))
    }

    @Test fun parseRulesRejectsUnknownMatchMode() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", mode = "contains")))
        assertTrue(p.error!!.contains("matchMode"))
    }

    @Test fun parseRulesRejectsUppercaseMatchMode() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", mode = "PREFIX")))
        assertTrue(p.error!!.contains("matchMode"))
    }

    @Test fun parseRulesRejectsDuplicateRule() {
        val raw = rulesJson(ruleJson("00A4"), ruleJson(" 00 a4 "))
        val p = HceRules.parseRulesJson(raw)
        assertTrue(p.error!!.startsWith("ERROR: "))
        assertTrue(p.error!!.contains("规则 2"))
        assertTrue(p.error!!.contains("重复"))
    }

    @Test fun parseRulesAllowsSameMatchDifferentMode() {
        val raw = rulesJson(
            ruleJson("00A4", mode = "prefix"),
            ruleJson("00A4", mode = "exact"),
        )
        val p = HceRules.parseRulesJson(raw)
        assertNull(p.error)
        assertEquals(2, p.rules.size)
    }

    @Test fun parseRulesErrorHasOneBasedRuleIndex() {
        val raw = rulesJson(ruleJson("00A4"), ruleJson("ZZZZ"))
        val p = HceRules.parseRulesJson(raw)
        assertEquals("ERROR: 规则 2 的 match 不是合法十六进制", p.error)
    }

    @Test fun parseRulesResponseWhitespaceOnlyNormalizesToEmpty() {
        val p = HceRules.parseRulesJson(rulesJson(ruleJson("00A4", response = "   ")))
        assertNull(p.error)
        assertEquals("", p.rules[0].response)
    }

    /* ------------------------- encode / decode -------------------------- */

    @Test fun encodeRulesStableFieldOrder() {
        val encoded = HceRules.encodeRules(listOf(rule("00A4", "prefix", "4142", "9000")))
        assertEquals(
            "[{\"match\":\"00A4\",\"matchMode\":\"prefix\",\"response\":\"4142\",\"sw\":\"9000\"}]",
            encoded,
        )
    }

    @Test fun encodeRulesRejectsOversizeJson() {
        val rules = (1..16).map { rule("%04X".format(it), "prefix", "AB".repeat(256), "9000") }
        val encoded = HceRules.encodeRules(rules)
        assertTrue(encoded.startsWith("ERROR: "))
        assertTrue(encoded.contains("8192"))
    }

    @Test fun decodeRulesNullReturnsNull() {
        assertNull(HceRules.decodeRules(null))
    }

    @Test fun decodeRulesInvalidJsonReturnsNull() {
        assertNull(HceRules.decodeRules("not json"))
    }

    @Test fun decodeRulesCorruptObjectReturnsNull() {
        assertNull(HceRules.decodeRules("{\"a\":1}"))
    }

    @Test fun decodeRulesEmptyArrayReturnsEmptyList() {
        assertEquals(emptyList<Rule>(), HceRules.decodeRules("[]"))
    }

    @Test fun decodeRulesRoundTrips() {
        val rules = listOf(
            rule("00A40400", "exact", "4142", "9000"),
            rule("00A4", "prefix", "", "6A82"),
        )
        val encoded = HceRules.encodeRules(rules)
        assertEquals(rules, HceRules.decodeRules(encoded))
    }

    /* ------------------------- normalize / bytes ------------------------ */

    @Test fun normalizeHexStripsWhitespaceAndUppercases() {
        assertEquals("0A1B2C", HceRules.normalizeHex(" 0a \t1b\n2c "))
    }

    @Test fun normalizeHexRejectsNonHex() {
        assertNull(HceRules.normalizeHex("0G"))
    }

    @Test fun normalizeHexRejectsOddLength() {
        assertNull(HceRules.normalizeHex("0A0"))
    }

    @Test fun bytesToHexFormatsUppercase() {
        assertEquals("00FF90AB", HceRules.bytesToHex(byteArrayOf(0x00, 0xFF.toByte(), 0x90.toByte(), 0xAB.toByte())))
    }

    @Test fun hexToBytesParsesUppercase() {
        val bytes = HceRules.hexToBytes("00FF90AB")
        assertEquals(4, bytes.size)
        assertEquals(0x00, bytes[0].toInt() and 0xFF)
        assertEquals(0xFF, bytes[1].toInt() and 0xFF)
        assertEquals(0x90, bytes[2].toInt() and 0xFF)
        assertEquals(0xAB, bytes[3].toInt() and 0xFF)
    }

    @Test fun hexBytesRoundTrip() {
        val hex = "F0010203040506"
        assertEquals(hex, HceRules.bytesToHex(HceRules.hexToBytes(hex)))
    }

    @Test fun validateApduNormalizes() {
        val (hex, err) = HceRules.validateApdu(" 0a 0b 0c 0d ")
        assertEquals("0A0B0C0D", hex)
        assertNull(err)
    }

    @Test fun validateApduRejectsEmpty() {
        val (_, err) = HceRules.validateApdu("   ")
        assertTrue(err!!.startsWith("ERROR: "))
    }

    @Test fun validateApduRejectsNonHex() {
        val (_, err) = HceRules.validateApdu("ZZZZ")
        assertTrue(err!!.contains("十六进制"))
    }

    @Test fun validateApduRejectsOddLength() {
        val (_, err) = HceRules.validateApdu("0A0")
        assertTrue(err!!.contains("偶数"))
    }

    @Test fun validateApduRejectsOneByte() {
        val (_, err) = HceRules.validateApdu("00")
        assertTrue(err!!.contains("4..261"))
    }

    @Test fun validateApduRejectsTwoBytes() {
        val (_, err) = HceRules.validateApdu("0000")
        assertTrue(err!!.contains("4..261"))
    }

    @Test fun validateApduRejectsThreeBytes() {
        val (_, err) = HceRules.validateApdu("000000")
        assertTrue(err!!.contains("4..261"))
    }

    @Test fun validateApduAcceptsMinAndMaxLength() {
        val (min, minErr) = HceRules.validateApdu("00000000")
        assertEquals("00000000", min)
        assertNull(minErr)
        val maxHex = "AB".repeat(261)
        val (max, maxErr) = HceRules.validateApdu(maxHex)
        assertEquals(maxHex, max)
        assertNull(maxErr)
        val (_, overErr) = HceRules.validateApdu("AB".repeat(262))
        assertTrue(overErr!!.contains("4..261"))
    }

    /* ----------------------------- matching ----------------------------- */

    @Test fun matchRulePrefixHit() {
        val rules = listOf(rule("00A4", "prefix"))
        assertEquals(0, HceRules.matchRule(rules, "00A40400"))
    }

    @Test fun matchRuleExactHit() {
        val rules = listOf(rule("00A40400", "exact"))
        assertEquals(0, HceRules.matchRule(rules, "00A40400"))
    }

    @Test fun matchRuleExactRejectsLongerApdu() {
        val rules = listOf(rule("00A4", "exact"))
        assertNull(HceRules.matchRule(rules, "00A40400"))
    }

    @Test fun matchRuleLongestPrefixWins() {
        val rules = listOf(rule("00A4", "prefix", "11"), rule("00A404", "prefix", "22"))
        assertEquals(1, HceRules.matchRule(rules, "00A40400"))
    }

    @Test fun matchRuleSameLengthEarlierWins() {
        val rules = listOf(rule("00A4", "exact", "11"), rule("00A4", "prefix", "22"))
        assertEquals(0, HceRules.matchRule(rules, "00A4"))
    }

    @Test fun matchRuleMissReturnsNull() {
        val rules = listOf(rule("00A4", "prefix"))
        assertNull(HceRules.matchRule(rules, "00B00000"))
    }

    @Test fun matchRuleExactAndPrefixLongestOverall() {
        val rules = listOf(
            rule("00A4", "prefix", "11"),
            rule("00A40400", "exact", "22"),
            rule("00A404", "prefix", "33"),
        )
        assertEquals(1, HceRules.matchRule(rules, "00A40400"))
    }

    /* ---------------------------- legacyResponse ------------------------ */

    @Test fun legacySelectWithLcReturnsIdentifier() {
        assertEquals(
            HceRules.LEGACY_IDENTIFIER_HEX to "9000",
            HceRules.legacyResponse("00A4040007F001020304050600"),
        )
    }

    @Test fun legacySelectMatchesAidFromOffsetFive() {
        assertEquals(
            HceRules.LEGACY_IDENTIFIER_HEX to "9000",
            HceRules.legacyResponse("00A4040099F0010203040506"),
        )
    }

    @Test fun legacySelectIgnoresLcByte() {
        assertEquals(
            HceRules.LEGACY_IDENTIFIER_HEX to "9000",
            HceRules.legacyResponse("00A404FFFFF0010203040506"),
        )
    }

    @Test fun legacySelectIgnoresFourthByte() {
        assertEquals(
            HceRules.LEGACY_IDENTIFIER_HEX to "9000",
            HceRules.legacyResponse("00A404FF07F001020304050600"),
        )
    }

    @Test fun legacyShortSelectNotMatchedAndReturnsNotFound() {
        assertEquals("" to "6A82", HceRules.legacyResponse("00A4040007F0010203"))
    }

    @Test fun legacyShortFourByteSelectReturnsNotFound() {
        assertEquals("" to "6A82", HceRules.legacyResponse("00A40400"))
    }

    @Test fun legacySecondByteZeroReturnsIdentifier() {
        assertEquals(
            HceRules.LEGACY_IDENTIFIER_HEX to "9000",
            HceRules.legacyResponse("00000000"),
        )
    }

    @Test fun legacyOtherClaAndNonSelectReturnsNotFound() {
        assertEquals("" to "6A82", HceRules.legacyResponse("80CA9F7F00"))
    }

    @Test fun legacyShortApduReturnsNotFound() {
        assertEquals("" to "6A82", HceRules.legacyResponse("00A404"))
        assertEquals("" to "6A82", HceRules.legacyResponse(""))
    }

    @Test fun legacySelectWithWrongAidFallsThroughToSecondByteCheck() {
        assertEquals("" to "6A82", HceRules.legacyResponse("00A4040007F0010203040599"))
    }

    /* ------------------------------ simulate ---------------------------- */

    @Test fun simulateEmptyRulesUsesLegacy() {
        val sim = HceRules.simulate(emptyList(), "00A4040007F001020304050600")
        assertEquals("legacy", sim.source)
        assertNull(sim.ruleIndex)
        assertEquals(HceRules.LEGACY_IDENTIFIER_HEX, sim.dataHex)
        assertEquals("9000", sim.sw)
        assertEquals(HceRules.LEGACY_IDENTIFIER_HEX + "9000", sim.responseHex)
    }

    @Test fun simulateRuleHit() {
        val rules = listOf(rule("00A4", "prefix", "AABB", "9100"))
        val sim = HceRules.simulate(rules, "00A40400")
        assertEquals("rule", sim.source)
        assertEquals(0, sim.ruleIndex)
        assertEquals("AABB", sim.dataHex)
        assertEquals("9100", sim.sw)
        assertEquals("AABB9100", sim.responseHex)
    }

    @Test fun simulateNonEmptyMissReturnsNone() {
        val rules = listOf(rule("00A4", "prefix"))
        val sim = HceRules.simulate(rules, "00B00000")
        assertEquals("none", sim.source)
        assertNull(sim.ruleIndex)
        assertEquals("", sim.dataHex)
        assertEquals("6A82", sim.sw)
        assertEquals("6A82", sim.responseHex)
    }

    @Test fun simulateRuleWithEmptyResponseReturnsSwOnly() {
        val rules = listOf(rule("00A4", "prefix", "", "9000"))
        val sim = HceRules.simulate(rules, "00A40400")
        assertEquals("rule", sim.source)
        assertEquals("", sim.dataHex)
        assertEquals("9000", sim.responseHex)
    }

    @Test fun simulateEmptyRulesNonSelectUsesLegacyNotFound() {
        val sim = HceRules.simulate(emptyList(), "80CA9F7F00")
        assertEquals("legacy", sim.source)
        assertEquals("6A82", sim.sw)
        assertEquals("", sim.dataHex)
    }

    /* ------------------------------- limits ----------------------------- */

    @Test fun limitsHasExactlySevenEntries() {
        assertEquals(7, HceRules.LIMITS.size)
    }

    @Test fun limitsCoverComplianceBoundaries() {
        val joined = HceRules.LIMITS.joinToString("\n")
        assertTrue(joined.contains("ISO-DEP"))
        assertTrue(joined.contains("F0010203040506"))
        assertTrue(joined.contains("MIFARE Classic"))
        assertTrue(joined.contains("UID"))
        assertTrue(joined.contains("银行卡"))
        assertTrue(joined.contains("hce_demo/rules"))
        assertTrue(joined.contains("legacy"))
        assertTrue(joined.contains("6A82"))
        assertTrue(joined.contains("256"))
        assertTrue(joined.contains("hceSupported/nfcEnabled"))
        assertTrue(joined.contains("不联网"))
    }


    /* ----------------------- storage size & decode ----------------------- */

    private fun oversizedRawJson(): String {
        val items = (0 until 16).joinToString(",") { i ->
            ruleJson(String.format("00%02X", i), response = "AB".repeat(256))
        }
        return "[$items]"
    }

    @Test fun parseRulesRejectsOversizedRawJson() {
        val raw = oversizedRawJson()
        assertTrue(raw.toByteArray(Charsets.UTF_8).size > HceRules.MAX_JSON_BYTES)
        val p = HceRules.parseRulesJson(raw)
        assertTrue(p.error!!.contains("8192"))
    }

    @Test fun decodeRulesRejectsOversizedRaw() {
        assertNull(HceRules.decodeRules(oversizedRawJson()))
    }

    @Test fun decodeRulesRejectsInvalidRuleFields() {
        assertNull(HceRules.decodeRules(rulesJson(ruleJson("ZZZZ"))))
        assertNull(HceRules.decodeRules(rulesJson(ruleJson("00A4", response = "GG"))))
        assertNull(HceRules.decodeRules(rulesJson(ruleJson("00A4", sw = "90"))))
    }

    @Test fun decodeRulesRejectsDuplicateRules() {
        val raw = rulesJson(ruleJson("00A4"), ruleJson("00a4"))
        assertNull(HceRules.decodeRules(raw))
    }

    @Test fun decodeRulesRejectsTooManyRules() {
        val items = (0 until 17).joinToString(",") { i -> ruleJson(String.format("00%02X", i)) }
        assertNull(HceRules.decodeRules("[$items]"))
    }

    @Test fun decodeRulesReturnsParsedRules() {
        val raw = rulesJson(ruleJson("00a4 0400", mode = "exact", response = "", sw = "6a82"))
        val rules = HceRules.decodeRules(raw)
        assertNotNull(rules)
        assertEquals(1, rules!!.size)
        assertEquals("00A40400", rules[0].match)
        assertEquals("exact", rules[0].matchMode)
        assertEquals("", rules[0].response)
        assertEquals("6A82", rules[0].sw)
    }

    @Test fun legacyUsesSecondByteNotCla() {
        val (data, sw) = HceRules.legacyResponse("80000000")
        assertEquals(HceRules.LEGACY_IDENTIFIER_HEX, data)
        assertEquals("9000", sw)
        val (_, sw2) = HceRules.legacyResponse("00CA0000")
        assertEquals("6A82", sw2)
    }

    @Test fun legacyShortSelectIsNotFound() {
        val (data, sw) = HceRules.legacyResponse("00A4040007F001")
        assertEquals("", data)
        assertEquals("6A82", sw)
    }

    @Test fun simulateShortApduWithRulesReturnsNone() {
        val rules = listOf(rule("00A4", "prefix"))
        val sim = HceRules.simulate(rules, "00A4")
        assertEquals("none", sim.source)
        assertNull(sim.ruleIndex)
        assertEquals("6A82", sim.sw)
    }

    @Test fun simulateMatchesLegacyWhenNoRules() {
        val samples = listOf(
            "00A4040007F001020304050600",
            "00000000",
            "00CA0000",
            "80CA9F7F00",
            "00",
        )
        for (apdu in samples) {
            val (data, sw) = HceRules.legacyResponse(apdu)
            val sim = HceRules.simulate(emptyList(), apdu)
            assertEquals("legacy", sim.source)
            assertEquals(data, sim.dataHex)
            assertEquals(sw, sim.sw)
            assertEquals(data + sw, sim.responseHex)
        }
    }
}
