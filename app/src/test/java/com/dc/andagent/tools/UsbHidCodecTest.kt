package com.dc.andagent.tools

import com.dc.andagent.usb.HidControl
import com.dc.andagent.usb.HidKeyboard
import com.dc.andagent.usb.HidKeyboardStream
import com.dc.andagent.usb.HidReportDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R158：HidReportDescriptor / HidKeyboard 纯 JVM 单测。
 * 报告描述符与 Boot 键盘报告均按 USB HID 1.11 规范手工构造，不依赖真机。
 */
class UsbHidCodecTest {
    private fun hex(s: String): ByteArray =
        s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { it.toInt(16).toByte() }.toByteArray()

    private val bootKeyboardDesc =
        "05 01 09 06 A1 01 05 07 19 E0 29 E7 15 00 25 01 75 01 95 08 81 02 " +
            "95 01 75 08 81 01 95 05 75 01 05 08 19 01 29 05 91 02 95 01 75 03 91 01 " +
            "95 06 75 08 15 00 25 65 05 07 19 00 29 65 81 00 C0"

    private val bootMouseDesc =
        "05 01 09 02 A1 01 09 01 A1 00 05 09 19 01 29 03 15 00 25 01 95 03 75 01 81 02 " +
            "95 01 75 05 81 01 05 01 09 30 09 31 09 38 15 81 25 7F 75 08 95 03 81 06 C0 C0"

    private fun report(vararg body: Int): ByteArray {
        require(body.size == 8)
        return ByteArray(8) { body[it].toByte() }
    }

    /* ------------------------- HidReportDescriptor ------------------------- */

    @Test
    fun bootKeyboardDescriptorParsed() {
        val d = HidReportDescriptor.parse(hex(bootKeyboardDesc))
        assertNotNull(d)
        d!!
        assertEquals(0x01, d.usagePage)
        assertEquals(0x06, d.usage)
        assertTrue(d.isKeyboard)
        assertFalse(d.isMouse)
        assertFalse(d.isConsumer)
        assertFalse(d.hasReportIds)
        val r = d.reports.getValue(0)
        assertEquals(64, r.inputBits)
        assertEquals(8, r.outputBits)
        assertEquals(0, r.featureBits)
    }

    @Test
    fun bootMouseDescriptorParsed() {
        val d = HidReportDescriptor.parse(hex(bootMouseDesc))!!
        assertEquals(0x01, d.usagePage)
        assertEquals(0x02, d.usage)
        assertTrue(d.isMouse)
        assertFalse(d.isKeyboard)
        assertFalse(d.hasReportIds)
        // 3 位按键 + 5 位常量填充 + 3×8 位轴 = 32 位输入报告。
        val r = d.reports.getValue(0)
        assertEquals(32, r.inputBits)
        assertEquals(0, r.outputBits)
        assertEquals(0, r.featureBits)
    }

    @Test
    fun reportIdDescriptorBucketsByReportId() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 01 85 01 05 07 75 08 95 06 81 00 " +
                "85 02 75 08 95 02 81 00 C0",
        ))!!
        assertTrue(d.hasReportIds)
        assertTrue(d.isKeyboard)
        assertEquals(2, d.reports.size)
        assertEquals(48, d.reports.getValue(1).inputBits)
        assertEquals(16, d.reports.getValue(2).inputBits)
    }

    @Test
    fun emptyInputReturnsNull() {
        assertNull(HidReportDescriptor.parse(ByteArray(0)))
    }

    @Test
    fun oversizedInputReturnsNull() {
        assertNull(HidReportDescriptor.parse(ByteArray(4097)))
    }

    @Test
    fun truncatedItemReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("05 01 09")))
        assertNull(HidReportDescriptor.parse(hex("05")))
    }

    @Test
    fun truncatedLongItemReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("FE 05 10 AA BB")))
        assertNull(HidReportDescriptor.parse(hex("FE")))
    }

    @Test
    fun extraEndCollectionReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("C0")))
        assertNull(HidReportDescriptor.parse(hex("05 01 09 06 A1 01 C0 C0")))
    }

    @Test
    fun longItemIsSkipped() {
        val d = HidReportDescriptor.parse(hex(
            "FE 02 10 AA BB 05 01 09 06 A1 01 75 08 95 01 81 01 C0",
        ))
        assertNotNull(d)
        assertEquals(0x01, d!!.usagePage)
        assertEquals(0x06, d.usage)
        assertEquals(8, d.reports.getValue(0).inputBits)
        // 1 个长 item + 05/09/A1/75/95/81/C0 共 7 个短 item。
        assertEquals(8, d.itemCount)
    }

    @Test
    fun itemCountIsExact() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 01 75 08 95 01 81 01 C0",
        ))!!
        assertEquals(7, d.itemCount)
    }

    @Test
    fun consumerDescriptorRecognized() {
        val d = HidReportDescriptor.parse(hex(
            "05 0C 09 01 A1 01 75 08 95 01 81 00 C0",
        ))!!
        assertEquals(0x0C, d.usagePage)
        assertEquals(0x01, d.usage)
        assertTrue(d.isConsumer)
        assertFalse(d.isKeyboard)
        assertFalse(d.isMouse)
    }

    @Test
    fun noApplicationCollectionYieldsMinusOne() {
        val d = HidReportDescriptor.parse(hex("05 01 75 08 95 01 81 01"))!!
        assertEquals(-1, d.usagePage)
        assertEquals(-1, d.usage)
        assertEquals(8, d.reports.getValue(0).inputBits)
    }

    @Test
    fun outputAndFeatureBitsAccumulated() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 01 75 08 95 02 B1 02 75 08 95 01 91 02 C0",
        ))!!
        val r = d.reports.getValue(0)
        assertEquals(0, r.inputBits)
        assertEquals(8, r.outputBits)
        assertEquals(16, r.featureBits)
    }

    @Test
    fun usageMinMaxDoNotOverrideFirstUsage() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 01 05 07 19 00 29 65 75 08 95 01 81 00 C0",
        ))!!
        assertEquals(0x06, d.usage)
        assertEquals(8, d.reports.getValue(0).inputBits)
    }

    @Test
    fun fourByteLittleEndianDataSupported() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 01 77 08 00 00 00 95 01 81 00 C0",
        ))!!
        assertEquals(8, d.reports.getValue(0).inputBits)
    }

    @Test
    fun globalPushPopRestoresReportSizeAndCount() {
        val d = HidReportDescriptor.parse(hex(
            "75 08 95 01 A4 75 01 81 00 B4 81 00",
        ))!!
        assertEquals(9, d.reports.getValue(0).inputBits)
    }

    @Test
    fun globalPushPopNestedRestoresState() {
        val d = HidReportDescriptor.parse(hex(
            "75 08 95 01 A4 75 01 95 02 A4 75 02 95 03 81 00 B4 81 00 B4 81 00",
        ))!!
        assertEquals(16, d.reports.getValue(0).inputBits)
    }

    @Test
    fun globalPushPopRestoresReportId() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 01 85 01 A4 85 02 75 08 95 01 81 00 B4 75 08 95 01 81 00 C0",
        ))!!
        assertTrue(d.hasReportIds)
        assertEquals(8, d.reports.getValue(1).inputBits)
        assertEquals(8, d.reports.getValue(2).inputBits)
    }

    @Test
    fun globalPushStackOverflowReturnsNull() {
        assertNotNull(HidReportDescriptor.parse(hex(List(32) { "A4" }.joinToString(" "))))
        assertNull(HidReportDescriptor.parse(hex(List(33) { "A4" }.joinToString(" "))))
    }

    @Test
    fun globalPopOnEmptyStackReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("B4")))
    }

    @Test
    fun usageSwitchCollectionIsNotApplication() {
        // A1 05 = Usage Switch collection：数据字节整体是类型码，不得按低 2 位误判为 Application。
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 05 75 08 95 01 81 00 C0",
        ))!!
        assertEquals(-1, d.usagePage)
        assertEquals(-1, d.usage)
        assertEquals(8, d.reports.getValue(0).inputBits)
    }

    @Test
    fun logicalCollectionIsNotApplication() {
        val d = HidReportDescriptor.parse(hex(
            "05 01 09 06 A1 02 75 08 95 01 81 00 C0",
        ))!!
        assertEquals(-1, d.usagePage)
        assertEquals(-1, d.usage)
    }

    @Test
    fun extendedUsageOverridesGlobalUsagePage() {
        // 32 位扩展 Usage（0B）自带 Usage Page 0x01 + Usage 0x06，覆盖当前 Global page 0x0C。
        val d = HidReportDescriptor.parse(hex(
            "05 0C 0B 06 00 01 00 A1 01 C0",
        ))!!
        assertEquals(0x01, d.usagePage)
        assertEquals(0x06, d.usage)
        assertTrue(d.isKeyboard)
    }

    @Test
    fun unclosedCollectionReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("05 01 09 06 A1 01")))
        assertNull(HidReportDescriptor.parse(hex("05 01 09 06 A1 01 09 01 A1 00")))
    }

    @Test
    fun reportSizeTimesCountOverflowReturnsNull() {
        // 32 × 0x04000000 = 0x80000000 > Int.MAX_VALUE
        assertNull(HidReportDescriptor.parse(hex("75 20 97 00 00 00 04 81 00")))
    }

    @Test
    fun accumulatedInputBitsOverflowReturnsNull() {
        // 每条 32 × 0x02000000 = 0x40000000，两条累加 = 0x80000000 > Int.MAX_VALUE
        assertNull(HidReportDescriptor.parse(hex(
            "75 20 97 00 00 00 02 81 00 81 00",
        )))
    }

    @Test
    fun reportIdOutOfRangeReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("86 01 01"))) // Report ID 257
    }

    @Test
    fun usagePageOutOfRangeReturnsNull() {
        assertNull(HidReportDescriptor.parse(hex("07 00 00 01 00"))) // usagePage 0x10000
    }

    /* ----------------------------- HidKeyboard ----------------------------- */

    @Test
    fun decodeLeftShiftModifier() {
        val k = HidKeyboard.decodeBoot(report(0x02, 0x00, 0, 0, 0, 0, 0, 0))!!
        assertEquals(listOf("LeftShift"), k.modifiers)
        assertTrue(k.keyCodes.isEmpty())
        assertFalse(k.rollover)
    }

    @Test
    fun decodeLeftCtrlAndLeftAltModifiers() {
        val k = HidKeyboard.decodeBoot(report(0x05, 0x00, 0, 0, 0, 0, 0, 0))!!
        assertEquals(listOf("LeftCtrl", "LeftAlt"), k.modifiers)
    }

    @Test
    fun decodeAllModifiersInBitOrder() {
        val k = HidKeyboard.decodeBoot(report(0xFF, 0x00, 0, 0, 0, 0, 0, 0))!!
        assertEquals(
            listOf(
                "LeftCtrl", "LeftShift", "LeftAlt", "LeftGUI",
                "RightCtrl", "RightShift", "RightAlt", "RightGUI",
            ),
            k.modifiers,
        )
    }

    @Test
    fun decodeSixKeyCodes() {
        val k = HidKeyboard.decodeBoot(report(0x00, 0x00, 0x04, 0x05, 0x06, 0x1E, 0x1F, 0x20))!!
        assertEquals(listOf(4, 5, 6, 30, 31, 32), k.keyCodes)
        assertEquals(listOf("a", "b", "c", "1", "2", "3"), k.keys)
        assertFalse(k.rollover)
    }

    @Test
    fun decodeAllZeroReleaseReport() {
        val k = HidKeyboard.decodeBoot(report(0, 0, 0, 0, 0, 0, 0, 0))!!
        assertTrue(k.modifiers.isEmpty())
        assertTrue(k.keyCodes.isEmpty())
        assertTrue(k.keys.isEmpty())
        assertFalse(k.rollover)
    }

    @Test
    fun decodeRolloverDetected() {
        val k = HidKeyboard.decodeBoot(report(0x00, 0x00, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01))!!
        assertTrue(k.rollover)
        assertTrue(k.keyCodes.isEmpty())
        assertTrue(k.keys.isEmpty())
    }

    @Test
    fun decodeShortReportReturnsNull() {
        assertNull(HidKeyboard.decodeBoot(ByteArray(0)))
        assertNull(HidKeyboard.decodeBoot(ByteArray(7)))
        assertNull(HidKeyboard.decodeBoot(ByteArray(8), -1))
        assertNull(HidKeyboard.decodeBoot(ByteArray(8), 1))
    }

    @Test
    fun decodeOffsetBoundaryDoesNotOverflow() {
        assertNull(HidKeyboard.decodeBoot(ByteArray(8), Int.MAX_VALUE))
        assertNull(HidKeyboard.decodeBoot(ByteArray(7), 0))
        assertNull(HidKeyboard.decodeBoot(ByteArray(8), -1))
        assertNotNull(HidKeyboard.decodeBoot(ByteArray(8), 0))
    }

    @Test
    fun decodeSupportsOffset() {
        val buf = ByteArray(12)
        buf[4] = 0x02
        buf[6] = 0x04
        val k = HidKeyboard.decodeBoot(buf, 4)!!
        assertEquals(listOf("LeftShift"), k.modifiers)
        assertEquals(listOf(4), k.keyCodes)
        assertEquals(listOf("a"), k.keys)
        assertNull(HidKeyboard.decodeBoot(buf, 5))
    }

    @Test
    fun decodeDuplicateKeyCodesPreserved() {
        val k = HidKeyboard.decodeBoot(report(0x00, 0x00, 0x04, 0x04, 0, 0, 0, 0))!!
        assertEquals(listOf(4, 4), k.keyCodes)
        assertEquals(listOf("a", "a"), k.keys)
    }

    @Test
    fun unknownKeyCodeFormatting() {
        assertEquals("usage_0x8F", HidKeyboard.keyName(0x8F))
    }

    @Test
    fun keyNameLettersAndDigits() {
        assertEquals("a", HidKeyboard.keyName(0x04))
        assertEquals("z", HidKeyboard.keyName(0x1D))
        assertEquals("1", HidKeyboard.keyName(0x1E))
        assertEquals("9", HidKeyboard.keyName(0x26))
        assertEquals("0", HidKeyboard.keyName(0x27))
    }

    @Test
    fun keyNameCommonAndFunctionKeys() {
        val cases = mapOf(
            0x28 to "Enter", 0x29 to "Esc", 0x2A to "Backspace", 0x2B to "Tab",
            0x2C to "Space", 0x2D to "Minus", 0x2E to "Equal", 0x2F to "LeftBracket",
            0x30 to "RightBracket", 0x31 to "Backslash", 0x32 to "NonUsHash",
            0x33 to "Semicolon", 0x34 to "Quote", 0x35 to "Grave", 0x36 to "Comma",
            0x37 to "Period", 0x38 to "Slash", 0x39 to "CapsLock",
            0x3A to "F1", 0x45 to "F12", 0x46 to "PrintScreen", 0x47 to "ScrollLock",
            0x48 to "Pause", 0x49 to "Insert", 0x4A to "Home", 0x4B to "PageUp",
            0x4C to "Delete", 0x4D to "End", 0x4E to "PageDown", 0x4F to "Right",
            0x50 to "Left", 0x51 to "Down", 0x52 to "Up", 0x53 to "NumLock",
            0x54 to "KeypadSlash", 0x55 to "KeypadStar", 0x56 to "KeypadMinus",
            0x57 to "KeypadPlus", 0x58 to "KeypadEnter", 0x59 to "Keypad1",
            0x61 to "Keypad9", 0x62 to "Keypad0", 0x63 to "KeypadDot",
            0x64 to "NonUsBackslash", 0x65 to "Application", 0x66 to "Power",
            0x67 to "KeypadEqual", 0x68 to "F13", 0x73 to "F24",
        )
        for ((code, expected) in cases) {
            assertEquals("code=0x%02X".format(code), expected, HidKeyboard.keyName(code))
        }
    }

    /* -------------------------------- diff -------------------------------- */

    @Test
    fun diffMultisetExample() {
        assertEquals(listOf(6) to listOf(4), HidKeyboard.diff(listOf(4, 5), listOf(5, 6)))
    }

    @Test
    fun diffFromEmptyToKey() {
        assertEquals(listOf(4) to emptyList<Int>(), HidKeyboard.diff(emptyList(), listOf(4)))
    }

    @Test
    fun diffKeyReleased() {
        assertEquals(emptyList<Int>() to listOf(4), HidKeyboard.diff(listOf(4), emptyList()))
    }

    @Test
    fun diffHandlesDuplicateKeyCodes() {
        assertEquals(listOf(4) to emptyList<Int>(), HidKeyboard.diff(listOf(4), listOf(4, 4)))
        assertEquals(listOf(6) to listOf(4, 5), HidKeyboard.diff(listOf(4, 4, 5), listOf(4, 6)))
    }

    @Test
    fun diffPreservesOrder() {
        assertEquals(listOf(7, 6) to listOf(5, 4), HidKeyboard.diff(listOf(5, 4), listOf(7, 6)))
    }

    @Test
    fun diffSameKeysIsEmpty() {
        assertEquals(emptyList<Int>() to emptyList<Int>(), HidKeyboard.diff(listOf(4, 5), listOf(4, 5)))
    }

    /* ---------------------------- HidKeyboardStream ---------------------------- */

    @Test
    fun streamPressRolloverStillPressedRelease() {
        val stream = HidKeyboardStream()
        val pressA = stream.accept(report(0x00, 0x00, 0x04, 0, 0, 0, 0, 0))
        assertFalse(pressA.invalid)
        assertNotNull(pressA.decoded)
        assertEquals(listOf(4), pressA.pressed)
        assertTrue(pressA.released.isEmpty())
        assertFalse(pressA.decoded!!.rollover)

        val rollover = stream.accept(report(0x00, 0x00, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01))
        assertFalse(rollover.invalid)
        assertTrue(rollover.decoded!!.rollover)
        assertTrue(rollover.pressed.isEmpty())
        assertTrue(rollover.released.isEmpty())

        // rollover 不更新 prevKeyCodes，仍按 a：不应产生虚假的按下/松开。
        val stillA = stream.accept(report(0x00, 0x00, 0x04, 0, 0, 0, 0, 0))
        assertTrue(stillA.pressed.isEmpty())
        assertTrue(stillA.released.isEmpty())

        val release = stream.accept(report(0, 0, 0, 0, 0, 0, 0, 0))
        assertTrue(release.pressed.isEmpty())
        assertEquals(listOf(4), release.released)
    }

    @Test
    fun streamShortReportDoesNotChangeState() {
        val stream = HidKeyboardStream()
        val pressA = stream.accept(report(0x00, 0x00, 0x04, 0, 0, 0, 0, 0))
        assertEquals(listOf(4), pressA.pressed)

        // 完整报告 → 短报告（len=7）：invalid，无解码字段，状态不变。
        val shortBuf = ByteArray(8)
        val shortReport = stream.accept(shortBuf, 7)
        assertTrue(shortReport.invalid)
        assertNull(shortReport.decoded)
        assertTrue(shortReport.pressed.isEmpty())
        assertTrue(shortReport.released.isEmpty())

        // 之后完整报告松开 a：仍应输出 released=[4]。
        val release = stream.accept(report(0, 0, 0, 0, 0, 0, 0, 0))
        assertFalse(release.invalid)
        assertEquals(listOf(4), release.released)
    }

    @Test
    fun streamRejectsLenGreaterThanBuffer() {
        val stream = HidKeyboardStream()
        val r = stream.accept(ByteArray(8), 9)
        assertTrue(r.invalid)
        assertNull(r.decoded)
        assertTrue(r.pressed.isEmpty())
        assertTrue(r.released.isEmpty())
    }

    @Test
    fun streamResetClearsPreviousKeys() {
        val stream = HidKeyboardStream()
        stream.accept(report(0x00, 0x00, 0x04, 0, 0, 0, 0, 0))
        stream.reset()
        val release = stream.accept(report(0, 0, 0, 0, 0, 0, 0, 0))
        assertTrue(release.released.isEmpty())
    }

    /* -------------------------------- HidControl -------------------------------- */

    @Test
    fun setIdleValuePutsDurationInHighByte() {
        // HID 1.11 §7.2.4：wValue 高字节 duration、低字节 Report ID。
        assertEquals(0x7D00, HidControl.setIdleValue(125, 0))
        assertEquals(0x0000, HidControl.setIdleValue(0, 0))
        assertEquals(0x0002, HidControl.setIdleValue(0, 2))
        assertEquals(0x7D02, HidControl.setIdleValue(125, 2))
        // 只取低 8 位，避免越界值写入相邻字节。
        assertEquals(0xFF00, HidControl.setIdleValue(0x1FF, 0))
    }

    @Test
    fun getIdleValueCarriesReportIdInLowByte() {
        assertEquals(0, HidControl.getIdleValue(0))
        assertEquals(3, HidControl.getIdleValue(3))
        assertEquals(0xFF, HidControl.getIdleValue(0x1FF))
    }

    @Test
    fun idleReportIdsForDeviceWithoutReportIds() {
        assertEquals(listOf(0), HidControl.idleReportIds(true, false, listOf(1, 2)))
        assertEquals(listOf(0), HidControl.idleReportIds(true, false, emptyList()))
    }

    @Test
    fun idleReportIdsEmptyWhenDescriptorUnknownOrIdsUnusable() {
        // 描述符未知：不修改 IDLE（避免用 Report ID 0 的全报告语义覆盖未知原值）。
        assertEquals(emptyList<Int>(), HidControl.idleReportIds(false, false, emptyList()))
        assertEquals(emptyList<Int>(), HidControl.idleReportIds(false, true, listOf(1, 2)))
        // 有 Report ID 但描述符没有任何合法 ID：同样跳过。
        assertEquals(emptyList<Int>(), HidControl.idleReportIds(true, true, emptyList()))
        assertEquals(emptyList<Int>(), HidControl.idleReportIds(true, true, listOf(0, 300, -1)))
    }

    @Test
    fun idleReportIdsForReportIdDeviceSortedDistinct() {
        assertEquals(listOf(1, 2, 5), HidControl.idleReportIds(true, true, listOf(5, 1, 2, 1)))
    }

    @Test
    fun idleReportIdsCappedAtMax() {
        val ids = HidControl.idleReportIds(true, true, (1..40).toList())
        assertEquals(HidControl.MAX_IDLE_IDS, ids.size)
        assertEquals(1, ids.first())
        assertEquals(HidControl.MAX_IDLE_IDS, ids.last())
    }
}
