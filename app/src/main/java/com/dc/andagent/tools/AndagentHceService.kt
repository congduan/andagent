package com.dc.andagent.tools

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

/**
 * Optional HCE card emulation for the static test AID F0010203040506 in res/xml/hce_aid_list.xml.
 *
 * When demo rules are saved (hce_demo/rules), matching APDUs are answered with the configured
 * response + SW and unmatched APDUs with 6A82. With no valid rules the legacy behavior applies:
 * SELECT of the test AID or a command whose second byte is 0x00 answers ANDAGENT + 9000,
 * anything else answers 6A82. APDUs shorter than 4 bytes always answer 6A82.
 */
class AndagentHceService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null || commandApdu.size < 4) return SW_FILE_NOT_FOUND
        val rules = HceDemoStore.read(this)
        if (rules != null && rules.isNotEmpty()) {
            val apduHex = HceRules.bytesToHex(commandApdu)
            val idx = HceRules.matchRule(rules, apduHex)
            if (idx == null) return SW_FILE_NOT_FOUND
            val rule = rules[idx]
            return HceRules.hexToBytes(rule.response + rule.sw)
        }
        return when {
            isSelectAid(commandApdu) -> IDENTIFIER + SW_OK
            (commandApdu[1].toInt() and 0xff) == 0x00 -> IDENTIFIER + SW_OK
            else -> SW_FILE_NOT_FOUND
        }
    }

    override fun onDeactivated(reason: Int) { /* nothing to release */ }

    private fun isSelectAid(apdu: ByteArray): Boolean {
        if ((apdu[0].toInt() and 0xff) != 0x00 || (apdu[1].toInt() and 0xff) != 0xA4 ||
            (apdu[2].toInt() and 0xff) != 0x04
        ) return false
        val aid = AID
        for (i in aid.indices) {
            val at = 5 + i
            if (at >= apdu.size || apdu[at] != aid[i]) return false
        }
        return true
    }

    companion object {
        private val AID = byteArrayOf(
            0xF0.toByte(), 0x01, 0x02, 0x03, 0x04, 0x05, 0x06,
        )
        private val IDENTIFIER = "ANDAGENT".toByteArray(Charsets.US_ASCII)
        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        private val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
    }
}
