package com.dc.andagent.tools

import com.dc.andagent.usb.BleHidStream
import com.dc.andagent.usb.HidReportDecoder
import com.dc.andagent.usb.HidReportLayout
import com.dc.andagent.usb.HidKeyboard
import com.dc.andagent.usb.ReportKind
import com.dc.andagent.usb.UsageSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R159：HidReportLayout / HidReportDecoder / BleHidStream 纯 JVM 单测。
 * 描述符与报告向量按 USB HID 1.11 / HOGP 手工构造，不依赖真机。
 */
class HidReportLayoutTest {
    private fun hex(s: String): ByteArray =
        s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { it.toInt(16).toByte() }.toByteArray()

    private val bootKeyboardDesc =
        "05 01 09 06 A1 01 05 07 19 E0 29 E7 15 00 25 01 75 01 95 08 81 02 " +
            "95 01 75 08 81 01 " +
            "95 05 75 01 05 08 19 01 29 05 91 02 95 01 75 03 91 01 " +
            "95 06 75 08 15 00 25 65 05 07 19 00 29 65 81 00 C0"

    private val consumerDesc =
        "05 0C 09 01 A1 01 15 00 26 FF 03 19 00 2A FF 03 75 10 95 01 81 00 C0"

    private val consumerTwoSlotDesc =
        "05 0C 09 01 A1 01 15 00 26 FF 03 19 00 2A FF 03 75 10 95 02 81 00 C0"

    private val reportIdKeyboardConsumerDesc =
        "05 01 09 06 A1 01 " +
            "85 01 05 07 19 E0 29 E7 15 00 25 01 75 01 95 08 81 02 " +
            "95 01 75 08 81 01 " +
            "95 06 75 08 15 00 25 65 05 07 19 00 29 65 81 00 " +
            "85 02 05 0C 15 00 26 FF 03 19 00 2A FF 03 75 10 95 01 81 00 C0"

    private val buttonsDesc =
        "05 01 09 02 A1 01 05 09 19 01 29 08 15 00 25 01 75 01 95 08 81 02 C0"

    private val mouseAxesDesc =
        "05 01 09 02 A1 01 05 01 09 30 09 31 15 81 25 7F 75 08 95 02 81 06 C0"

    private fun bootKeyboardLayout(): HidReportLayout =
        HidReportLayout.parse(hex(bootKeyboardDesc))!!

    private fun bootPayload(
        mod: Int = 0,
        k0: Int = 0,
        k1: Int = 0,
        k2: Int = 0,
        k3: Int = 0,
        k4: Int = 0,
        k5: Int = 0,
    ): ByteArray = byteArrayOf(
        mod.toByte(), 0, k0.toByte(), k1.toByte(), k2.toByte(), k3.toByte(), k4.toByte(), k5.toByte(),
    )

    /* ------------------------- HidReportLayout.parse ------------------------- */

    @Test
    fun bootKeyboardFieldsAndOffsets() {
        val layout = bootKeyboardLayout()
        assertFalse(layout.hasReportIds)
        assertEquals(listOf(0), layout.inputReportIds)
        assertEquals(5, layout.fields.size)
        assertEquals(64, layout.maxInputBits(0))

        val mod = layout.fields[0]
        assertEquals(0, mod.reportId)
        assertEquals(1, mod.reportType)
        assertEquals(0, mod.bitOffset)
        assertEquals(1, mod.bitSize)
        assertEquals(8, mod.count)
        assertEquals(0x07, mod.usagePage)
        assertEquals((0xE0..0xE7).toList(), mod.usages)
        assertTrue(mod.isVariable)
        assertFalse(mod.isConstant)
        assertFalse(mod.isRelative)

        val pad = layout.fields[1]
        assertEquals(8, pad.bitOffset)
        assertEquals(8, pad.bitSize)
        assertEquals(1, pad.count)
        assertTrue(pad.isConstant)
        assertFalse(pad.isVariable)
        assertTrue(pad.usages.isEmpty())

        val keys = layout.fields[4]
        assertEquals(1, keys.reportType)
        assertEquals(16, keys.bitOffset)
        assertEquals(8, keys.bitSize)
        assertEquals(6, keys.count)
        assertEquals(0x07, keys.usagePage)
        assertFalse(keys.isVariable)
        assertEquals(6, keys.usages.size)
        assertEquals(0, keys.usageMin)
        assertEquals(0x65, keys.usageMax)
    }

    @Test
    fun bootKeyboardOutputOffsetsAreIndependent() {
        val layout = bootKeyboardLayout()
        val out = layout.fields[2]
        assertEquals(2, out.reportType)
        assertEquals(0, out.bitOffset)
        assertEquals(1, out.bitSize)
        assertEquals(5, out.count)
        assertEquals(0x08, out.usagePage)
        assertEquals(listOf(1, 2, 3, 4, 5), out.usages)
        assertTrue(out.isVariable)
        val outPad = layout.fields[3]
        assertEquals(2, outPad.reportType)
        assertEquals(5, outPad.bitOffset)
        assertEquals(3, outPad.bitSize)
        assertTrue(outPad.isConstant)
    }

    @Test
    fun bootKeyboardKindIsKeyboard() {
        assertEquals(ReportKind.KEYBOARD, bootKeyboardLayout().inputKind(0))
    }

    @Test
    fun consumerDescriptorLayout() {
        val layout = HidReportLayout.parse(hex(consumerDesc))!!
        assertEquals(1, layout.fields.size)
        val f = layout.fields[0]
        assertEquals(0x0C, f.usagePage)
        assertEquals(16, f.bitSize)
        assertEquals(1, f.count)
        assertEquals(0, f.usageMin)
        assertEquals(0x3FF, f.usageMax)
        assertEquals(listOf(0), f.usages)
        assertFalse(f.isVariable)
        assertEquals(ReportKind.CONSUMER, layout.inputKind(0))
    }

    @Test
    fun reportIdBucketsHaveIndependentOffsets() {
        val layout = HidReportLayout.parse(hex(reportIdKeyboardConsumerDesc))!!
        assertTrue(layout.hasReportIds)
        assertEquals(listOf(1, 2), layout.inputReportIds)
        assertEquals(64, layout.maxInputBits(1))
        assertEquals(16, layout.maxInputBits(2))
        assertEquals(ReportKind.KEYBOARD, layout.inputKind(1))
        assertEquals(ReportKind.CONSUMER, layout.inputKind(2))

        val keys = layout.inputFields(1).last()
        assertEquals(16, keys.bitOffset)
        val consumer = layout.inputFields(2).single()
        assertEquals(0, consumer.bitOffset)
        assertEquals(16, consumer.bitSize)
    }

    @Test
    fun outputAndFeatureHaveSeparateOffsetsFromInput() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 75 08 95 02 81 00 75 08 95 01 91 00 75 08 95 03 B1 00 C0",
        ))!!
        assertEquals(3, layout.fields.size)
        val input = layout.fields[0]
        val output = layout.fields[1]
        val feature = layout.fields[2]
        assertEquals(1, input.reportType)
        assertEquals(0, input.bitOffset)
        assertEquals(2, output.reportType)
        assertEquals(0, output.bitOffset)
        assertEquals(3, feature.reportType)
        assertEquals(0, feature.bitOffset)
        assertEquals(3, feature.count)
        assertEquals(16, layout.maxInputBits(0))
    }

    @Test
    fun pushPopRestoresReportSizeAndCount() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 75 08 95 01 A4 75 01 95 02 81 00 B4 81 00 C0",
        ))!!
        assertEquals(2, layout.fields.size)
        val first = layout.fields[0]
        assertEquals(0, first.bitOffset)
        assertEquals(1, first.bitSize)
        assertEquals(2, first.count)
        val second = layout.fields[1]
        assertEquals(2, second.bitOffset)
        assertEquals(8, second.bitSize)
        assertEquals(1, second.count)
    }

    @Test
    fun pushPopRestoresReportId() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 85 01 75 08 95 01 A4 85 02 81 00 B4 81 00 C0",
        ))!!
        assertEquals(listOf(1, 2), layout.inputReportIds)
        assertEquals(2, layout.fields[0].reportId)
        assertEquals(1, layout.fields[1].reportId)
        assertEquals(8, layout.maxInputBits(1))
        assertEquals(8, layout.maxInputBits(2))
    }

    @Test
    fun pushStackOverflowAndPopUnderflowReturnNull() {
        assertNotNull(HidReportLayout.parse(hex(List(32) { "A4" }.joinToString(" "))))
        assertNull(HidReportLayout.parse(hex(List(33) { "A4" }.joinToString(" "))))
        assertNull(HidReportLayout.parse(hex("B4")))
    }

    @Test
    fun extendedUsageSplitsPageAndUsage() {
        val layout = HidReportLayout.parse(hex(
            "05 0C 09 01 A1 01 0B CD 00 0C 00 15 00 26 FF 03 75 10 95 01 81 02 C0",
        ))!!
        val f = layout.fields.single()
        assertEquals(0x0C, f.usagePage)
        assertEquals(listOf(0xCD), f.usages)
        assertEquals(ReportKind.CONSUMER, layout.inputKind(0))
    }

    @Test
    fun longItemIsSkipped() {
        val layout = HidReportLayout.parse(hex(
            "FE 02 10 AA BB 05 01 09 06 A1 01 75 08 95 01 81 01 C0",
        ))!!
        assertEquals(1, layout.fields.size)
        assertEquals(8, layout.fields[0].bitSize)
        assertTrue(layout.fields[0].isConstant)
    }

    @Test
    fun truncatedLongItemReturnsNull() {
        assertNull(HidReportLayout.parse(hex("FE")))
        assertNull(HidReportLayout.parse(hex("FE 05 10 AA BB")))
    }

    @Test
    fun emptyOrOversizedDescriptorReturnsNull() {
        assertNull(HidReportLayout.parse(ByteArray(0)))
        assertNull(HidReportLayout.parse(ByteArray(4097)))
    }

    @Test
    fun truncatedItemsReturnNull() {
        assertNull(HidReportLayout.parse(hex("05")))
        assertNull(HidReportLayout.parse(hex("05 01 09")))
        assertNull(HidReportLayout.parse(hex("75 08 95")))
    }

    @Test
    fun unclosedCollectionReturnsNull() {
        assertNull(HidReportLayout.parse(hex("05 01 09 06 A1 01")))
        assertNull(HidReportLayout.parse(hex("05 01 09 06 A1 01 09 01 A1 00")))
    }

    @Test
    fun negativeCollectionDepthReturnsNull() {
        assertNull(HidReportLayout.parse(hex("C0")))
        assertNull(HidReportLayout.parse(hex("05 01 09 06 A1 01 C0 C0")))
    }

    @Test
    fun nestedCollectionsParse() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 09 01 A1 00 75 08 95 01 81 01 C0 C0",
        ))
        assertNotNull(layout)
        assertEquals(1, layout!!.fields.size)
    }

    @Test
    fun reportSizeZeroWithCountReturnsNull() {
        assertNull(HidReportLayout.parse(hex("75 00 95 01 81 00")))
        assertNull(HidReportLayout.parse(hex("75 00 95 01 B1 00")))
    }

    @Test
    fun reportSizeZeroWithZeroCountIsAllowed() {
        val layout = HidReportLayout.parse(hex("05 01 09 06 A1 01 75 00 95 00 81 00 C0"))
        assertNotNull(layout)
        assertEquals(0, layout!!.fields.single().bitSize)
        assertEquals(0, layout.fields.single().count)
    }

    @Test
    fun cumulativeBitsOver65536ReturnsNull() {
        assertNull(HidReportLayout.parse(hex("75 08 96 01 20 81 00")))
        assertNull(HidReportLayout.parse(hex("75 20 97 00 00 00 04 81 00")))
    }

    @Test
    fun exactly65536BitsIsAllowed() {
        val layout = HidReportLayout.parse(hex("75 08 96 00 20 81 00"))
        assertNotNull(layout)
        assertEquals(65536, layout!!.maxInputBits(0))
    }

    @Test
    fun reportIdOutOfRangeReturnsNull() {
        assertNull(HidReportLayout.parse(hex("86 01 01")))
    }

    @Test
    fun usagePageOutOfRangeReturnsNull() {
        assertNull(HidReportLayout.parse(hex("07 00 00 01 00")))
    }

    @Test
    fun usageRangeExpansionCappedAt256() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 19 00 2A FF FF 75 08 96 E8 03 81 00 C0",
        ))!!
        val f = layout.fields.single()
        assertEquals(1000, f.count)
        assertEquals(256, f.usages.size)
        assertEquals(0, f.usages.first())
        assertEquals(255, f.usages.last())
        assertEquals(0, f.usageMin)
        assertEquals(0xFFFF, f.usageMax)
    }

    @Test
    fun usageRangeExpansionCappedAtCount() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 19 00 29 FF 75 08 95 0A 81 00 C0",
        ))!!
        val f = layout.fields.single()
        assertEquals(10, f.usages.size)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), f.usages)
        // 区段模型保留完整 256 长度，不受诊断 usages 截断影响。
        assertEquals(listOf(UsageSegment(0, 256, 0x01)), f.usageSegments)
        assertEquals(256L, f.usageTotalLength)
    }

    @Test
    fun buttonsDescriptorIsButtons() {
        val layout = HidReportLayout.parse(hex(buttonsDesc))!!
        val f = layout.fields.single()
        assertEquals(0x09, f.usagePage)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8), f.usages)
        assertTrue(f.isVariable)
        assertEquals(ReportKind.BUTTONS, layout.inputKind(0))
    }

    @Test
    fun mouseRelativeAxesDescriptorIsMouse() {
        val layout = HidReportLayout.parse(hex(mouseAxesDesc))!!
        val f = layout.fields.single()
        assertEquals(0x01, f.usagePage)
        assertEquals(listOf(0x30, 0x31), f.usages)
        assertTrue(f.isRelative)
        assertEquals(ReportKind.MOUSE, layout.inputKind(0))
    }

    @Test
    fun buttonsTakePriorityOverMouseAxes() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 02 A1 01 05 09 19 01 29 03 75 01 95 03 81 02 " +
                "05 01 09 30 09 31 75 08 95 02 81 06 C0",
        ))!!
        assertEquals(ReportKind.BUTTONS, layout.inputKind(0))
    }

    @Test
    fun inputKindUnknownIsOther() {
        val layout = HidReportLayout.parse(hex(
            "05 01 09 06 A1 01 75 08 95 01 81 00 C0",
        ))!!
        assertEquals(ReportKind.OTHER, layout.inputKind(0))
        assertEquals(ReportKind.OTHER, layout.inputKind(9))
    }

    /* --------------------------- HidReportDecoder.bits --------------------------- */

    @Test
    fun bitsReadsLsbFirstWithinByte() {
        val payload = byteArrayOf(0x01)
        assertEquals(1L, HidReportDecoder.bits(payload, 0, 1))
        assertEquals(0L, HidReportDecoder.bits(payload, 1, 1))
        assertEquals(1L, HidReportDecoder.bits(payload, 0, 8))
    }

    @Test
    fun bitsCrossesByteBoundary() {
        val payload = byteArrayOf(0x80.toByte(), 0x01)
        assertEquals(3L, HidReportDecoder.bits(payload, 7, 2))
        assertEquals(0x0180L, HidReportDecoder.bits(payload, 0, 9))
    }

    @Test
    fun bitsHandlesOutOfRangeSafely() {
        val payload = byteArrayOf(0x01)
        assertEquals(0L, HidReportDecoder.bits(payload, -1, 1))
        assertEquals(0L, HidReportDecoder.bits(payload, 8, 1))
        assertEquals(0L, HidReportDecoder.bits(payload, 0, 0))
    }

    /* ---------------------------- HidReportDecoder ---------------------------- */

    @Test
    fun decodeBootKeyboardPressA() {
        val layout = bootKeyboardLayout()
        val d = HidReportDecoder.decode(layout, 0, bootPayload(k0 = 0x04))!!
        assertEquals(ReportKind.KEYBOARD, d.kind)
        assertTrue(d.modifiers.isEmpty())
        assertEquals(listOf(4), d.keyCodes)
        assertEquals(listOf("a"), d.keyNames)
        assertFalse(d.rollover)
    }

    @Test
    fun decodeBootKeyboardModifiers() {
        val layout = bootKeyboardLayout()
        val d = HidReportDecoder.decode(layout, 0, bootPayload(mod = 0x02))!!
        assertEquals(listOf("LeftShift"), d.modifiers)
        assertTrue(d.keyCodes.isEmpty())
    }

    @Test
    fun decodeAllModifiersInBitOrder() {
        val layout = bootKeyboardLayout()
        val d = HidReportDecoder.decode(layout, 0, bootPayload(mod = 0xFF))!!
        assertEquals(
            listOf(
                "LeftCtrl", "LeftShift", "LeftAlt", "LeftGUI",
                "RightCtrl", "RightShift", "RightAlt", "RightGUI",
            ),
            d.modifiers,
        )
    }

    @Test
    fun decodeMultipleKeysAndSkipZero() {
        val layout = bootKeyboardLayout()
        val d = HidReportDecoder.decode(layout, 0, bootPayload(k0 = 0x04, k1 = 0, k2 = 0x1E, k3 = 0x2C))!!
        assertEquals(listOf(4, 30, 44), d.keyCodes)
        assertEquals(listOf("a", "1", "Space"), d.keyNames)
    }

    @Test
    fun decodeConstantPaddingBitsIgnored() {
        val layout = bootKeyboardLayout()
        val payload = byteArrayOf(0x00, 0xFF.toByte(), 0x04, 0, 0, 0, 0, 0)
        val d = HidReportDecoder.decode(layout, 0, payload)!!
        assertEquals(listOf(4), d.keyCodes)
        assertEquals(listOf("a"), d.keyNames)
    }

    @Test
    fun decodeRolloverDetected() {
        val layout = bootKeyboardLayout()
        val d = HidReportDecoder.decode(layout, 0, bootPayload(k0 = 1, k1 = 1, k2 = 1, k3 = 1, k4 = 1, k5 = 1))!!
        assertTrue(d.rollover)
        assertTrue(d.keyCodes.isEmpty())
        assertTrue(d.keyNames.isEmpty())
    }

    @Test
    fun decodeShortPayloadReturnsNull() {
        val layout = bootKeyboardLayout()
        assertNull(HidReportDecoder.decode(layout, 0, ByteArray(7)))
        assertNull(HidReportDecoder.decode(layout, 0, ByteArray(0)))
    }

    @Test
    fun decodeLongerPayloadAllowed() {
        val layout = bootKeyboardLayout()
        val payload = ByteArray(10)
        payload[2] = 0x04
        val d = HidReportDecoder.decode(layout, 0, payload)!!
        assertEquals(listOf(4), d.keyCodes)
    }

    @Test
    fun decodeUnknownReportIdReturnsNull() {
        val layout = bootKeyboardLayout()
        assertNull(HidReportDecoder.decode(layout, 3, ByteArray(8)))
    }

    @Test
    fun decodeConsumerPlayPause() {
        val layout = HidReportLayout.parse(hex(consumerDesc))!!
        val d = HidReportDecoder.decode(layout, 0, byteArrayOf(0xCD.toByte(), 0x00))!!
        assertEquals(ReportKind.CONSUMER, d.kind)
        assertEquals(listOf(0xCD), d.consumerUsages)
        assertEquals("Play/Pause", HidReportDecoder.consumerName(d.consumerUsages.single()))
    }

    @Test
    fun decodeConsumerUnknownUsage() {
        val layout = HidReportLayout.parse(hex(consumerDesc))!!
        val d = HidReportDecoder.decode(layout, 0, byteArrayOf(0xFF.toByte(), 0x00))!!
        assertEquals(listOf(0xFF), d.consumerUsages)
        assertEquals("consumer_0x00FF", HidReportDecoder.consumerName(0xFF))
    }

    @Test
    fun decodeConsumerTwoSlotsAndSkipZero() {
        val layout = HidReportLayout.parse(hex(consumerTwoSlotDesc))!!
        val d = HidReportDecoder.decode(layout, 0, byteArrayOf(0xCD.toByte(), 0, 0xE9.toByte(), 0))!!
        assertEquals(listOf(0xCD, 0xE9), d.consumerUsages)
        val d2 = HidReportDecoder.decode(layout, 0, byteArrayOf(0, 0, 0xE9.toByte(), 0))!!
        assertEquals(listOf(0xE9), d2.consumerUsages)
    }

    @Test
    fun decodeReportIdKeyboardAndConsumerIndependently() {
        val layout = HidReportLayout.parse(hex(reportIdKeyboardConsumerDesc))!!
        val k = HidReportDecoder.decode(layout, 1, bootPayload(k0 = 0x05))!!
        assertEquals(ReportKind.KEYBOARD, k.kind)
        assertEquals(listOf(5), k.keyCodes)
        val c = HidReportDecoder.decode(layout, 2, byteArrayOf(0xCD.toByte(), 0x00))!!
        assertEquals(ReportKind.CONSUMER, c.kind)
        assertEquals(listOf(0xCD), c.consumerUsages)
        assertNull(HidReportDecoder.decode(layout, 2, ByteArray(1)))
    }

    @Test
    fun decodeConsumerVariableBitmap() {
        // Usage Page 0x0C, Usage 0xCD, 1 位 Variable：变量消费类位图（不是 Array）
        val desc = "05 0C 09 01 A1 01 05 0C 09 CD 15 00 25 01 75 01 95 01 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val d = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(ReportKind.CONSUMER, d.kind)
        assertEquals(listOf(0xCD), d.consumerUsages)
        val up = HidReportDecoder.decode(layout, 0, byteArrayOf(0x00))!!
        assertTrue(up.consumerUsages.isEmpty())
    }

    @Test
    fun decodeKeyboardVariableNkro() {
        // 两个 1 位 Variable 键：0x04(a) 与 0x05(b)
        val desc = "05 01 09 06 A1 01 05 07 09 04 09 05 15 00 25 01 75 01 95 02 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val d = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(ReportKind.KEYBOARD, d.kind)
        assertEquals(listOf(4), d.keyCodes)
        assertEquals(listOf("a"), d.keyNames)
        val both = HidReportDecoder.decode(layout, 0, byteArrayOf(0x03))!!
        assertEquals(listOf(4, 5), both.keyCodes)
        assertEquals(listOf("a", "b"), both.keyNames)
    }

    @Test
    fun decodeArrayUsesLogicalMinimum() {
        // Logical Min=1, Max=2，Local Usage [0xCD, 0xE9]：报告值 1→0xCD，2→0xE9
        val desc = "05 0C 09 01 A1 01 15 01 25 02 09 CD 09 E9 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val d1 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(listOf(0xCD), d1.consumerUsages)
        val d2 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x02))!!
        assertEquals(listOf(0xE9), d2.consumerUsages)
        val d3 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x03))!!
        assertTrue(d3.consumerUsages.isEmpty())
    }

    @Test
    fun unsupportedVariableWidthFallsBackToNull() {
        // 4 位 Variable 消费类字段（当前解码器不支持）→ unsupportedInput 且 decode=null，不得当作无按键
        // Usage 声明在 Collection 内（否则会被 usageSegments 为空抢先拦下，测不到位宽限制）。
        val desc = "05 0C A1 01 09 CD 15 00 25 0F 75 04 95 01 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        assertTrue(layout.fields.single().usageSegments.isNotEmpty())
        assertTrue(layout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(layout, 0, byteArrayOf(0x01)))
        // 键盘页 16 位 Array 也不支持
        val desc2 = "05 01 09 06 A1 01 05 07 19 00 29 65 15 00 25 65 75 10 95 01 81 00 C0"
        val layout2 = HidReportLayout.parse(hex(desc2))!!
        assertTrue(layout2.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(layout2, 0, byteArrayOf(0x04, 0x00)))
    }

    @Test
    fun crossPageUsagesMarkReportUnsupported() {
        // 同一 1 位 Variable 字段 Count=2，两个扩展 Usage 分属 page 0x07 与 0x0C。
        val desc = "05 0C 09 01 A1 01 0B 04 00 07 00 0B E9 00 0C 00 15 00 25 01 75 01 95 02 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(setOf(0x07, 0x0C), f.usagePages)
        assertEquals(
            listOf(UsageSegment(0x04, 1, 0x07), UsageSegment(0xE9, 1, 0x0C)),
            f.usageSegments,
        )
        assertTrue(layout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(layout, 0, byteArrayOf(0x02)))
        val ev = BleHidStream(layout).accept(0, byteArrayOf(0x02))
        assertTrue(ev.invalid)
        assertNull(ev.decoded)
    }

    @Test
    fun singlePageExtendedUsagesStillDecode() {
        val desc = "05 0C 09 01 A1 01 0B CD 00 0C 00 0B E9 00 0C 00 15 00 25 01 75 01 95 02 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(0x0C, f.usagePage)
        assertEquals(setOf(0x0C), f.usagePages)
        assertFalse(layout.unsupportedInput(0))
        val d1 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(listOf(0xCD), d1.consumerUsages)
        val d2 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x02))!!
        assertEquals(listOf(0xE9), d2.consumerUsages)
        val both = HidReportDecoder.decode(layout, 0, byteArrayOf(0x03))!!
        assertEquals(listOf(0xCD, 0xE9), both.consumerUsages)
    }

    @Test
    fun decodeButtonsBitmap() {
        val layout = HidReportLayout.parse(hex(buttonsDesc))!!
        val d = HidReportDecoder.decode(layout, 0, byteArrayOf(0x05))!!
        assertEquals(ReportKind.BUTTONS, d.kind)
        assertEquals(listOf(1, 3), d.buttonBits)
    }

    @Test
    fun mouseAxesFieldUnsupportedButKindRemainsMouse() {
        // 鼠标轴（Usage Page 0x01）超出当前解码范围：decode 返回 null 退化 raw，
        // 但 inputKind 仍保留 MOUSE 用于 inputKinds 输出。
        val layout = HidReportLayout.parse(hex(mouseAxesDesc))!!
        assertTrue(layout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(layout, 0, byteArrayOf(0x05, 0xFB.toByte())))
        assertEquals(ReportKind.MOUSE, layout.inputKind(0))
    }

    @Test
    fun unsupportedFieldLayoutsFallBackToRaw() {
        // Button Page Array（Collection 内 Usage Min 1 / Max 4、Logical 0..3、Size=8、Count=1、Array）。
        val buttonArrayDesc = "05 09 A1 01 19 01 29 04 15 00 25 03 75 08 95 01 81 00 C0"
        val buttonArrayLayout = HidReportLayout.parse(hex(buttonArrayDesc))!!
        assertTrue(buttonArrayLayout.fields.single().usageSegments.isNotEmpty())
        assertTrue(buttonArrayLayout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(buttonArrayLayout, 0, byteArrayOf(0x01)))
        assertTrue(BleHidStream(buttonArrayLayout).accept(0, byteArrayOf(0x01)).invalid)

        // Button 非 1 位 Variable（4 位），Usage 在 Collection 内。
        val buttonVariableDesc = "05 09 A1 01 09 01 15 00 25 0F 75 04 95 01 81 02 C0"
        val buttonVariableLayout = HidReportLayout.parse(hex(buttonVariableDesc))!!
        assertTrue(buttonVariableLayout.fields.single().usageSegments.isNotEmpty())
        assertTrue(buttonVariableLayout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(buttonVariableLayout, 0, byteArrayOf(0x01)))
        assertTrue(BleHidStream(buttonVariableLayout).accept(0, byteArrayOf(0x01)).invalid)

        // 厂商页字段（Usage Page 0xFF00）：未知/厂商页不支持，但 kind 判定保持 OTHER。
        val vendorDesc = "06 00 FF 09 01 A1 01 09 02 15 00 25 01 75 01 95 01 81 02 C0"
        val vendorLayout = HidReportLayout.parse(hex(vendorDesc))!!
        assertTrue(vendorLayout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(vendorLayout, 0, byteArrayOf(0x01)))
        assertEquals(ReportKind.OTHER, vendorLayout.inputKind(0))

        // 无 Usage 字段（usageSegments 为空）无法映射，同样退化 raw。
        val noUsageDesc = "05 07 A1 01 75 01 95 01 81 02 C0"
        val noUsageLayout = HidReportLayout.parse(hex(noUsageDesc))!!
        assertTrue(noUsageLayout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(noUsageLayout, 0, byteArrayOf(0x01)))

        // 正例：Button 1 位 Variable、键盘、消费类描述符仍可解码。
        assertFalse(HidReportLayout.parse(hex(buttonsDesc))!!.unsupportedInput(0))
        assertFalse(bootKeyboardLayout().unsupportedInput(0))
        assertFalse(HidReportLayout.parse(hex(consumerDesc))!!.unsupportedInput(0))
    }

    @Test
    fun consumerNameKnownConstants() {
        val cases = mapOf(
            0x0030 to "Power",
            0x0040 to "Menu",
            0x006F to "Brightness Increment",
            0x0070 to "Brightness Decrement",
            0x00B0 to "Play",
            0x00B1 to "Pause",
            0x00B2 to "Record",
            0x00B3 to "Fast Forward",
            0x00B4 to "Rewind",
            0x00B5 to "Scan Next Track",
            0x00B6 to "Scan Previous Track",
            0x00B7 to "Stop",
            0x00B8 to "Eject",
            0x00CD to "Play/Pause",
            0x00E2 to "Mute",
            0x00E9 to "Volume Increment",
            0x00EA to "Volume Decrement",
            0x0192 to "Calculator",
            0x0194 to "Local Machine Browser",
            0x0196 to "Internet Browser",
            0x0221 to "AC Search",
            0x0222 to "AC Go To",
            0x0223 to "AC Home",
            0x0224 to "AC Back",
            0x0225 to "AC Forward",
            0x0226 to "AC Stop",
            0x0227 to "AC Refresh",
            0x0228 to "AC Bookmarks",
        )
        for ((usage, name) in cases) {
            assertEquals("usage=0x%04X".format(usage), name, HidReportDecoder.consumerName(usage))
        }
    }

    @Test
    fun consumerNameUnknownFormattedUppercase() {
        assertEquals("consumer_0x1234", HidReportDecoder.consumerName(0x1234))
        assertEquals("consumer_0x0000", HidReportDecoder.consumerName(0))
    }

    /* ------------------------------ BleHidStream ------------------------------ */

    @Test
    fun streamKeyboardPressAndRelease() {
        val stream = BleHidStream(bootKeyboardLayout())
        val press = stream.accept(0, bootPayload(k0 = 0x04))
        assertFalse(press.invalid)
        assertEquals(listOf(4), press.pressedKeys)
        assertTrue(press.releasedKeys.isEmpty())
        assertEquals(ReportKind.KEYBOARD, press.decoded!!.kind)

        val release = stream.accept(0, bootPayload())
        assertEquals(listOf(4), release.releasedKeys)
        assertTrue(release.pressedKeys.isEmpty())
    }

    @Test
    fun streamRepeatedKeyMultisetDiff() {
        val stream = BleHidStream(bootKeyboardLayout())
        val press = stream.accept(0, bootPayload(k0 = 0x04))
        assertEquals(listOf(4), press.pressedKeys)
        val duplicate = stream.accept(0, bootPayload(k0 = 0x04, k1 = 0x04))
        assertEquals(listOf(4), duplicate.pressedKeys)
        assertTrue(duplicate.releasedKeys.isEmpty())
        val next = stream.accept(0, bootPayload(k0 = 0x04, k1 = 0x06))
        assertEquals(listOf(6), next.pressedKeys)
        assertEquals(listOf(4), next.releasedKeys)
    }

    @Test
    fun streamRolloverDoesNotUpdatePrev() {
        val stream = BleHidStream(bootKeyboardLayout())
        stream.accept(0, bootPayload(k0 = 0x04))
        val roll = stream.accept(0, bootPayload(k0 = 1, k1 = 1, k2 = 1, k3 = 1, k4 = 1, k5 = 1))
        assertFalse(roll.invalid)
        assertTrue(roll.decoded!!.rollover)
        assertTrue(roll.pressedKeys.isEmpty())
        assertTrue(roll.releasedKeys.isEmpty())

        val stillA = stream.accept(0, bootPayload(k0 = 0x04))
        assertTrue(stillA.pressedKeys.isEmpty())
        assertTrue(stillA.releasedKeys.isEmpty())

        val release = stream.accept(0, bootPayload())
        assertEquals(listOf(4), release.releasedKeys)
    }

    @Test
    fun streamInvalidShortReportDoesNotUpdatePrev() {
        val stream = BleHidStream(bootKeyboardLayout())
        stream.accept(0, bootPayload(k0 = 0x04))
        val bad = stream.accept(0, ByteArray(7))
        assertTrue(bad.invalid)
        assertNull(bad.decoded)
        assertTrue(bad.pressedKeys.isEmpty())
        assertTrue(bad.releasedKeys.isEmpty())

        val release = stream.accept(0, bootPayload())
        assertEquals(listOf(4), release.releasedKeys)
    }

    @Test
    fun streamConsumerDiff() {
        val layout = HidReportLayout.parse(hex(consumerDesc))!!
        val stream = BleHidStream(layout)
        val p = stream.accept(0, byteArrayOf(0xCD.toByte(), 0))
        assertEquals(listOf(0xCD), p.pressedConsumer)
        assertTrue(p.releasedConsumer.isEmpty())

        val swap = stream.accept(0, byteArrayOf(0xE9.toByte(), 0))
        assertEquals(listOf(0xE9), swap.pressedConsumer)
        assertEquals(listOf(0xCD), swap.releasedConsumer)

        val up = stream.accept(0, byteArrayOf(0, 0))
        assertTrue(up.pressedConsumer.isEmpty())
        assertEquals(listOf(0xE9), up.releasedConsumer)
    }

    @Test
    fun streamButtonDiff() {
        val layout = HidReportLayout.parse(hex(buttonsDesc))!!
        val stream = BleHidStream(layout)
        val p = stream.accept(0, byteArrayOf(0x01))
        assertEquals(listOf(1), p.pressedButtons)
        assertTrue(p.releasedButtons.isEmpty())
        val swap = stream.accept(0, byteArrayOf(0x04))
        assertEquals(listOf(3), swap.pressedButtons)
        assertEquals(listOf(1), swap.releasedButtons)
        val up = stream.accept(0, byteArrayOf(0x00))
        assertEquals(listOf(3), up.releasedButtons)
    }

    @Test
    fun streamKeyboardArrayNegativeLogicalMinDiff() {
        val desc = "05 01 09 06 A1 01 15 FF 25 00 05 07 09 04 09 05 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val stream = BleHidStream(layout)
        val press = stream.accept(0, byteArrayOf(0xFF.toByte()))
        assertFalse(press.invalid)
        assertEquals(listOf(0x04), press.decoded!!.keyCodes)
        assertEquals(listOf(0x04), press.pressedKeys)
        assertTrue(press.releasedKeys.isEmpty())

        val swap = stream.accept(0, byteArrayOf(0x00))
        assertEquals(listOf(0x05), swap.decoded!!.keyCodes)
        assertEquals(listOf(0x05), swap.pressedKeys)
        assertEquals(listOf(0x04), swap.releasedKeys)

        // 0x01 越界（索引 2），keyCodes 为空 → 释放上一个键。
        val release = stream.accept(0, byteArrayOf(0x01))
        assertTrue(release.decoded!!.keyCodes.isEmpty())
        assertTrue(release.pressedKeys.isEmpty())
        assertEquals(listOf(0x05), release.releasedKeys)
    }

    @Test
    fun streamNegativeLogicalMinKeyboardRolloverDoesNotUpdatePrev() {
        // Logical Min=-127, Max=1, Usage 0x00..0xFF：原始字节 0x01 在值域内且索引为 128。
        val desc = "05 01 09 06 A1 01 05 07 15 81 25 01 19 00 29 FF 75 08 95 02 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(-127L, f.logicalMin)
        assertEquals(1L, f.logicalMax)
        assertEquals(2, f.count)
        assertFalse(layout.unsupportedInput(0))

        val stream = BleHidStream(layout)
        val first = stream.accept(0, byteArrayOf(0x00, 0xFF.toByte()))
        assertFalse(first.invalid)
        assertEquals(listOf(127, 126), first.decoded!!.keyCodes)
        assertEquals(listOf(127, 126), first.pressedKeys)
        assertTrue(first.releasedKeys.isEmpty())

        val roll = stream.accept(0, byteArrayOf(0x01, 0x01))
        assertFalse(roll.invalid)
        assertTrue(roll.decoded!!.rollover)
        assertTrue(roll.decoded!!.keyCodes.isEmpty())
        assertTrue(roll.pressedKeys.isEmpty())
        assertTrue(roll.releasedKeys.isEmpty())

        // prev 仍是 [127, 126]：再次收到同一有效载荷不应产生 pressed/released。
        val again = stream.accept(0, byteArrayOf(0x00, 0xFF.toByte()))
        assertFalse(again.invalid)
        assertEquals(listOf(127, 126), again.decoded!!.keyCodes)
        assertTrue(again.pressedKeys.isEmpty())
        assertTrue(again.releasedKeys.isEmpty())
    }

    @Test
    fun streamMultipleReportIdsInterleaved() {
        val layout = HidReportLayout.parse(hex(reportIdKeyboardConsumerDesc))!!
        val stream = BleHidStream(layout)
        val k1 = stream.accept(1, bootPayload(k0 = 0x04))
        assertEquals(listOf(4), k1.pressedKeys)
        val c1 = stream.accept(2, byteArrayOf(0xCD.toByte(), 0))
        assertEquals(listOf(0xCD), c1.pressedConsumer)
        // 同一 reportId 的差分状态互不影响。
        val k2 = stream.accept(1, bootPayload(k0 = 0x04, k1 = 0x05))
        assertEquals(listOf(5), k2.pressedKeys)
        assertTrue(k2.releasedKeys.isEmpty())
        val c2 = stream.accept(2, byteArrayOf(0xCD.toByte(), 0))
        assertTrue(c2.pressedConsumer.isEmpty())
        assertTrue(c2.releasedConsumer.isEmpty())
    }

    @Test
    fun streamResetClearsPreviousSets() {
        val stream = BleHidStream(bootKeyboardLayout())
        stream.accept(0, bootPayload(k0 = 0x04))
        stream.reset()
        val release = stream.accept(0, bootPayload())
        assertTrue(release.releasedKeys.isEmpty())
    }

    @Test
    fun streamUnknownReportIdIsInvalid() {
        val stream = BleHidStream(bootKeyboardLayout())
        val r = stream.accept(7, ByteArray(8))
        assertTrue(r.invalid)
        assertNull(r.decoded)
    }

    @Test
    fun keyNamesReuseHidKeyboardNames() {
        val layout = bootKeyboardLayout()
        val d = HidReportDecoder.decode(layout, 0, bootPayload(k0 = 0x28, k1 = 0x29, k2 = 0x2C))!!
        assertEquals(listOf(0x28, 0x29, 0x2C), d.keyCodes)
        assertEquals(listOf("Enter", "Esc", "Space"), d.keyNames)
        assertEquals(HidKeyboard.keyName(0x28), d.keyNames[0])
    }

    @Test
    fun decodeConsumerArrayValueZeroMapsToFirstUsageWhenLogicalMinZero() {
        // Logical Min=0、Logical Max=1，Local Usage [0xCD, 0xE9]：
        // 报告值 0 经 logicalMin 映射到 usages[0]=0xCD，而不是被当作 usage 0 过滤掉。
        val desc = "05 0C 09 01 A1 01 15 00 25 01 09 CD 09 E9 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(0L, f.logicalMin)
        assertEquals(listOf(0xCD, 0xE9), f.usages)
        assertEquals(ReportKind.CONSUMER, layout.inputKind(0))

        val zero = HidReportDecoder.decode(layout, 0, byteArrayOf(0x00))!!
        assertEquals(listOf(0xCD), zero.consumerUsages)
        val one = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(listOf(0xE9), one.consumerUsages)
        // 越界索引不得映射
        val two = HidReportDecoder.decode(layout, 0, byteArrayOf(0x02))!!
        assertTrue(two.consumerUsages.isEmpty())
    }

    @Test
    fun decodeKeyboardArrayLogicalMinZeroAndMultisetDiffOnAllZeroPayload() {
        // Logical Min=0 + Local Usage [0x04, 0x05]，8 位 array count=2。
        // 报告值按 logicalMin 偏移后作为 usage 列表索引：0 → 0x04，1 → 0x05。
        val desc = "05 01 09 06 A1 01 15 00 25 01 05 07 09 04 09 05 75 08 95 02 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.inputFields(0).single()
        assertEquals(0L, f.logicalMin)
        assertEquals(listOf(0x04, 0x05), f.usages)
        assertEquals(2, f.count)
        assertEquals(ReportKind.KEYBOARD, layout.inputKind(0))

        // 全 0x00 载荷 → 两个槽位索引都为 0 → keyCodes [0x04, 0x04]
        val zero = HidReportDecoder.decode(layout, 0, byteArrayOf(0x00, 0x00))!!
        assertFalse(zero.rollover)
        assertEquals(listOf(0x04, 0x04), zero.keyCodes)
        assertEquals(listOf("a", "a"), zero.keyNames)

        // 载荷 [0x00, 0x01] → keyCodes [0x04, 0x05]，切到全 0x00（keyCodes [0x04, 0x04]）：
        // HidKeyboard.diff 为多重集差：prev={4:1,5:1} → cur={4:2}，故 pressed=[4]、released=[5]。
        val stream = BleHidStream(layout)
        val first = stream.accept(0, byteArrayOf(0x00, 0x01))
        assertFalse(first.invalid)
        assertEquals(listOf(0x04, 0x05), first.decoded!!.keyCodes)
        assertEquals(listOf(0x04, 0x05), first.pressedKeys)
        assertTrue(first.releasedKeys.isEmpty())

        val second = stream.accept(0, byteArrayOf(0x00, 0x00))
        assertFalse(second.invalid)
        assertEquals(listOf(0x04, 0x04), second.decoded!!.keyCodes)
        assertEquals(listOf(0x04), second.pressedKeys)
        assertEquals(listOf(0x05), second.releasedKeys)

        val (pressed, released) = HidKeyboard.diff(listOf(0x04, 0x05), listOf(0x04, 0x04))
        assertEquals(pressed, second.pressedKeys)
        assertEquals(released, second.releasedKeys)

        // 原始载荷字节 [0x04, 0x05] 是越界索引（usage 列表仅 2 项）→ keyCodes 为空；
        // 切到全 0x00 后按多重集差得到 pressed=[4,4]、released=[]。
        val streamRaw = BleHidStream(layout)
        val rawFirst = streamRaw.accept(0, byteArrayOf(0x04, 0x05))
        assertFalse(rawFirst.invalid)
        assertTrue(rawFirst.decoded!!.keyCodes.isEmpty())
        assertTrue(rawFirst.pressedKeys.isEmpty())
        val rawSecond = streamRaw.accept(0, byteArrayOf(0x00, 0x00))
        assertEquals(listOf(0x04, 0x04), rawSecond.decoded!!.keyCodes)
        assertEquals(listOf(0x04, 0x04), rawSecond.pressedKeys)
        assertTrue(rawSecond.releasedKeys.isEmpty())
    }

    @Test
    fun decodeConsumerMixedExplicitAndRangeUsagesInDescriptorOrder() {
        // Usage 0x00 后跟 Usage Minimum 0xB0 / Usage Maximum 0xB1：
        // 展开顺序应为 [0x00, 0xB0, 0xB1]，而不是丢弃区间只剩 [0x00]。
        val desc = "05 0C 09 01 A1 01 15 00 25 02 09 00 19 B0 29 B1 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(0x0C, f.usagePage)
        assertEquals(listOf(0x00, 0xB0, 0xB1), f.usages)
        assertEquals(ReportKind.CONSUMER, layout.inputKind(0))

        // 报告值 0 映射到 usage 0，decode 过滤 usage 0 后为空。
        val zero = HidReportDecoder.decode(layout, 0, byteArrayOf(0x00))!!
        assertTrue(zero.consumerUsages.isEmpty())
        val play = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(listOf(0xB0), play.consumerUsages)
        assertEquals("Play", HidReportDecoder.consumerName(0xB0))
        val pause = HidReportDecoder.decode(layout, 0, byteArrayOf(0x02))!!
        assertEquals(listOf(0xB1), pause.consumerUsages)
        assertEquals("Pause", HidReportDecoder.consumerName(0xB1))

        val stream = BleHidStream(layout)
        val first = stream.accept(0, byteArrayOf(0x01))
        assertEquals(listOf(0xB0), first.pressedConsumer)
        assertTrue(first.releasedConsumer.isEmpty())
        val second = stream.accept(0, byteArrayOf(0x02))
        assertEquals(listOf(0xB1), second.pressedConsumer)
        assertEquals(listOf(0xB0), second.releasedConsumer)
    }

    @Test
    fun decodeConsumerArrayNegativeLogicalMin() {
        // Logical Min=-1, Logical Max=0, Usage [0xCD, 0xE9]：0xFF 表示 -1 → 索引 0，
        // 0x00 表示 0 → 索引 1。
        val desc = "05 0C 09 01 A1 01 15 FF 25 00 09 CD 09 E9 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(-1L, f.logicalMin)
        assertEquals(0L, f.logicalMax)
        assertEquals(listOf(0xCD, 0xE9), f.usages)
        assertFalse(layout.unsupportedInput(0))

        val ff = HidReportDecoder.decode(layout, 0, byteArrayOf(0xFF.toByte()))!!
        assertEquals(listOf(0xCD), ff.consumerUsages)
        val zero = HidReportDecoder.decode(layout, 0, byteArrayOf(0x00))!!
        assertEquals(listOf(0xE9), zero.consumerUsages)

        val stream = BleHidStream(layout)
        val first = stream.accept(0, byteArrayOf(0x00))
        assertEquals(listOf(0xE9), first.pressedConsumer)
        assertTrue(first.releasedConsumer.isEmpty())
        val second = stream.accept(0, byteArrayOf(0xFF.toByte()))
        assertEquals(listOf(0xCD), second.pressedConsumer)
        assertEquals(listOf(0xE9), second.releasedConsumer)
    }

    @Test
    fun usageSegmentsPreserveMultipleRangeOrder() {
        // 依次声明范围 B0..B1、E9..EA；旧实现把纯范围截断到 count=1 只剩 [B0] 且回退最后区间，
        // 导致 0x01 被误映射为 0xEA。区段模型按描述符顺序保留完整索引。
        val desc = "05 0C 09 01 A1 01 15 00 26 FF 00 19 B0 29 B1 19 E9 29 EA 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(0x0C, f.usagePage)
        assertEquals(
            listOf(UsageSegment(0xB0, 2, 0x0C), UsageSegment(0xE9, 2, 0x0C)),
            f.usageSegments,
        )
        assertEquals(4L, f.usageTotalLength)
        assertEquals(
            listOf(0xB0, 0xB1, 0xE9, 0xEA),
            f.usageSegments.flatMap { seg -> (0 until seg.length).map { seg.min + it } },
        )
        assertFalse(layout.unsupportedInput(0))

        val p1 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertEquals(listOf(0xB1), p1.consumerUsages)
        val p2 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x02))!!
        assertEquals(listOf(0xE9), p2.consumerUsages)
        val p3 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x03))!!
        assertEquals(listOf(0xEA), p3.consumerUsages)
        val p4 = HidReportDecoder.decode(layout, 0, byteArrayOf(0x04))!!
        assertTrue(p4.consumerUsages.isEmpty())

        val stream = BleHidStream(layout)
        val first = stream.accept(0, byteArrayOf(0x01))
        assertEquals(listOf(0xB1), first.pressedConsumer)
        assertTrue(first.releasedConsumer.isEmpty())
        val second = stream.accept(0, byteArrayOf(0x02))
        assertEquals(listOf(0xE9), second.pressedConsumer)
        assertEquals(listOf(0xB1), second.releasedConsumer)
    }

    @Test
    fun usageSegmentsKeepExplicitUsageAfterLargeRange() {
        // 范围 0x0000..0x01FF 后接显式 Usage 0x00CD：总长 513。
        // 旧实现把 usages 截断为 256 项（最后一项被塞成 0x00CD），索引 255 误报 Play/Pause。
        val desc8 = "05 0C 09 01 A1 01 15 00 26 00 02 1A 00 00 2A FF 01 09 CD 75 08 95 01 81 00 C0"
        val layout8 = HidReportLayout.parse(hex(desc8))!!
        val f8 = layout8.fields.single()
        assertEquals(
            listOf(UsageSegment(0x0000, 512, 0x0C), UsageSegment(0x00CD, 1, 0x0C)),
            f8.usageSegments,
        )
        assertEquals(513L, f8.usageTotalLength)
        assertFalse(layout8.unsupportedInput(0))
        val at255 = HidReportDecoder.decode(layout8, 0, byteArrayOf(0xFF.toByte()))!!
        assertEquals(listOf(0x00FF), at255.consumerUsages)
        val at205 = HidReportDecoder.decode(layout8, 0, byteArrayOf(0xCD.toByte()))!!
        assertEquals(listOf(0x00CD), at205.consumerUsages)

        // 16 位 array 才能覆盖索引 512（显式 Usage 0x00CD）。
        val desc16 = "05 0C 09 01 A1 01 15 00 26 00 02 1A 00 00 2A FF 01 09 CD 75 10 95 01 81 00 C0"
        val layout16 = HidReportLayout.parse(hex(desc16))!!
        val f16 = layout16.fields.single()
        assertEquals(
            listOf(UsageSegment(0x0000, 512, 0x0C), UsageSegment(0x00CD, 1, 0x0C)),
            f16.usageSegments,
        )
        val idx255 = HidReportDecoder.decode(layout16, 0, byteArrayOf(0xFF.toByte(), 0x00))!!
        assertEquals(listOf(0x00FF), idx255.consumerUsages)
        val idx512 = HidReportDecoder.decode(layout16, 0, byteArrayOf(0x00, 0x02))!!
        assertEquals(listOf(0x00CD), idx512.consumerUsages)
        val idx513 = HidReportDecoder.decode(layout16, 0, byteArrayOf(0x01, 0x02))!!
        assertTrue(idx513.consumerUsages.isEmpty())

        // 有状态流：16 位布局依次索引 255 → 512 → 0，验证 pressed/released 差分。
        val stream = BleHidStream(layout16)
        val at255Event = stream.accept(0, byteArrayOf(0xFF.toByte(), 0x00))
        assertFalse(at255Event.invalid)
        assertEquals(listOf(0x00FF), at255Event.pressedConsumer)
        assertTrue(at255Event.releasedConsumer.isEmpty())

        val at512Event = stream.accept(0, byteArrayOf(0x00, 0x02))
        assertFalse(at512Event.invalid)
        assertEquals(listOf(0x00CD), at512Event.pressedConsumer)
        assertEquals(listOf(0x00FF), at512Event.releasedConsumer)

        val releaseEvent = stream.accept(0, byteArrayOf(0x00, 0x00))
        assertFalse(releaseEvent.invalid)
        assertTrue(releaseEvent.pressedConsumer.isEmpty())
        assertEquals(listOf(0x00CD), releaseEvent.releasedConsumer)
        assertTrue(releaseEvent.decoded!!.consumerUsages.isEmpty())
    }

    @Test
    fun decodeConsumerArrayNegativeLogicalMin16And32Bit() {
        val desc16 = "05 0C 09 01 A1 01 16 FF FF 26 00 00 09 CD 09 E9 75 10 95 01 81 00 C0"
        val layout16 = HidReportLayout.parse(hex(desc16))!!
        val f16 = layout16.fields.single()
        assertEquals(-1L, f16.logicalMin)
        assertEquals(0L, f16.logicalMax)
        assertEquals(16, f16.bitSize)
        assertFalse(layout16.unsupportedInput(0))
        val ff16 = HidReportDecoder.decode(
            layout16, 0, byteArrayOf(0xFF.toByte(), 0xFF.toByte()),
        )!!
        assertEquals(listOf(0xCD), ff16.consumerUsages)
        val zero16 = HidReportDecoder.decode(layout16, 0, byteArrayOf(0x00, 0x00))!!
        assertEquals(listOf(0xE9), zero16.consumerUsages)

        val desc32 =
            "05 0C 09 01 A1 01 17 FF FF FF FF 27 00 00 00 00 09 CD 09 E9 75 20 95 01 81 00 C0"
        val layout32 = HidReportLayout.parse(hex(desc32))!!
        val f32 = layout32.fields.single()
        assertEquals(-1L, f32.logicalMin)
        assertEquals(0L, f32.logicalMax)
        assertEquals(32, f32.bitSize)
        assertFalse(layout32.unsupportedInput(0))
        val ff32 = HidReportDecoder.decode(
            layout32, 0,
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
        )!!
        assertEquals(listOf(0xCD), ff32.consumerUsages)
        val zero32 = HidReportDecoder.decode(
            layout32, 0, byteArrayOf(0x00, 0x00, 0x00, 0x00),
        )!!
        assertEquals(listOf(0xE9), zero32.consumerUsages)
    }

    @Test
    fun decodeKeyboardArrayNegativeLogicalMin() {
        // Logical Min=-1, Logical Max=0, Usage [0x04, 0x05]：0xFF→-1→索引 0→0x04，
        // 0x00→0→索引 1→0x05，0x01→1→索引 2 越界。
        val desc = "05 01 09 06 A1 01 15 FF 25 00 05 07 09 04 09 05 75 08 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.inputFields(0).single()
        assertEquals(-1L, f.logicalMin)
        assertEquals(0L, f.logicalMax)
        assertEquals(listOf(0x04, 0x05), f.usages)
        assertFalse(layout.unsupportedInput(0))

        val ff = HidReportDecoder.decode(layout, 0, byteArrayOf(0xFF.toByte()))!!
        assertEquals(listOf(0x04), ff.keyCodes)
        assertEquals(listOf("a"), ff.keyNames)
        val zero = HidReportDecoder.decode(layout, 0, byteArrayOf(0x00))!!
        assertEquals(listOf(0x05), zero.keyCodes)
        assertEquals(listOf("b"), zero.keyNames)
        val one = HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!
        assertTrue(one.keyCodes.isEmpty())
    }

    @Test
    fun oversizedFieldWidthOver62FallsBackToRaw() {
        // 64 位 Consumer Array（Size=0x40）：超过 bits() 62 位读取上限，必须整体退化为 raw。
        val desc64 = "05 0C 09 01 A1 01 15 00 25 01 09 00 09 CD 75 40 95 01 81 00 C0"
        val layout64 = HidReportLayout.parse(hex(desc64))!!
        val f64 = layout64.fields.single()
        assertEquals(64, f64.bitSize)
        assertTrue(layout64.unsupportedInput(0))
        val payload = byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0)
        assertNull(HidReportDecoder.decode(layout64, 0, payload))
        assertTrue(BleHidStream(layout64).accept(0, payload).invalid)

        // 正例：32 位 Consumer Array（未超上限）仍可解码。
        val desc32 = "05 0C 09 01 A1 01 15 00 25 01 09 CD 09 E9 75 20 95 01 81 00 C0"
        val layout32 = HidReportLayout.parse(hex(desc32))!!
        assertEquals(32, layout32.fields.single().bitSize)
        assertFalse(layout32.unsupportedInput(0))
        val d32 = HidReportDecoder.decode(
            layout32, 0, byteArrayOf(0x00, 0x00, 0x00, 0x00),
        )!!
        assertEquals(listOf(0xCD), d32.consumerUsages)
    }

    @Test
    fun negativeLogicalMinUnsupportedArrayWidthFallsBackToRaw() {
        // 12 位 Consumer Array 且 Logical Min=-1：无法确定位宽做符号扩展 → unsupportedInput。
        val desc = "05 0C 09 01 A1 01 15 FF 25 00 09 CD 09 E9 75 0C 95 01 81 00 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(-1L, f.logicalMin)
        assertEquals(12, f.bitSize)
        assertTrue(layout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(layout, 0, byteArrayOf(0x00, 0x00)))
    }

    @Test
    fun extendedUsageWithZeroPageIsStillExtended() {
        // 4 字节 Usage 一律是扩展 Usage：高 16 位是 page，即使为 0 也不能继承当前 Usage Page。
        val desc = "05 0C 09 01 A1 01 09 CD 0B E9 00 00 00 15 00 25 01 75 01 95 02 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(
            listOf(UsageSegment(0xCD, 1, 0x0C), UsageSegment(0xE9, 1, 0x00)),
            f.usageSegments,
        )
        assertEquals(setOf(0x0C, 0x00), f.usagePages)
        assertTrue(layout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(layout, 0, byteArrayOf(0x02)))
        val ev = BleHidStream(layout).accept(0, byteArrayOf(0x02))
        assertTrue(ev.invalid)
        assertNull(ev.decoded)

        // Usage Minimum/Maximum 的 4 字节形式同理（page 0x0000 区间 0x0000..0x0003）。
        // 0x0000 页不在解码器支持页内，单页同样退化为 raw。
        val rangeDesc = "05 0C A1 01 1B 00 00 00 00 2B 03 00 00 00 15 00 25 03 75 08 95 01 81 00 C0"
        val rangeLayout = HidReportLayout.parse(hex(rangeDesc))!!
        val fr = rangeLayout.fields.single()
        assertEquals(listOf(UsageSegment(0x0000, 4, 0x0000)), fr.usageSegments)
        assertEquals(setOf(0x00), fr.usagePages)
        assertTrue(rangeLayout.unsupportedInput(0))
        assertNull(HidReportDecoder.decode(rangeLayout, 0, byteArrayOf(0x01)))
    }

    @Test
    fun variableFieldReusesLastUsageWhenFewerUsagesThanCount() {
        // HID 1.11 §6.2.2.8：Local Usage 数量少于 Report Count 时，剩余控件复用最后一个 Usage。
        val desc = "05 0C 09 01 A1 01 09 CD 15 00 25 01 75 01 95 02 81 02 C0"
        val layout = HidReportLayout.parse(hex(desc))!!
        val f = layout.fields.single()
        assertEquals(listOf(UsageSegment(0xCD, 1, 0x0C)), f.usageSegments)
        assertFalse(layout.unsupportedInput(0))
        assertTrue(HidReportDecoder.decode(layout, 0, byteArrayOf(0x00))!!.consumerUsages.isEmpty())
        assertEquals(listOf(0xCD), HidReportDecoder.decode(layout, 0, byteArrayOf(0x01))!!.consumerUsages)
        // 第二位（idx=1）超出 1 个 Usage，复用最后一个 Usage 0xCD。
        assertEquals(listOf(0xCD), HidReportDecoder.decode(layout, 0, byteArrayOf(0x02))!!.consumerUsages)
        assertEquals(
            listOf(0xCD, 0xCD),
            HidReportDecoder.decode(layout, 0, byteArrayOf(0x03))!!.consumerUsages,
        )

        val stream = BleHidStream(layout)
        val first = stream.accept(0, byteArrayOf(0x01))
        assertEquals(listOf(0xCD), first.pressedConsumer)
        val second = stream.accept(0, byteArrayOf(0x02))
        assertTrue(second.pressedConsumer.isEmpty())
        assertTrue(second.releasedConsumer.isEmpty())
        val third = stream.accept(0, byteArrayOf(0x00))
        assertEquals(listOf(0xCD), third.releasedConsumer)
        assertTrue(third.pressedConsumer.isEmpty())

        // 键盘 1 位 Variable 字段同样复用：Count=2 只声明 Usage 0x04(a)。
        val kbDesc = "05 01 09 06 A1 01 05 07 09 04 15 00 25 01 75 01 95 02 81 02 C0"
        val kbLayout = HidReportLayout.parse(hex(kbDesc))!!
        val both = HidReportDecoder.decode(kbLayout, 0, byteArrayOf(0x03))!!
        assertEquals(listOf(4, 4), both.keyCodes)
        assertEquals(listOf("a", "a"), both.keyNames)

        // 按钮字段同样复用最后一个 Usage（不再回退为 idx+1）。
        val btnDesc = "05 09 09 01 A1 01 09 01 15 00 25 01 75 01 95 03 81 02 C0"
        val btnLayout = HidReportLayout.parse(hex(btnDesc))!!
        val btn = HidReportDecoder.decode(btnLayout, 0, byteArrayOf(0x04))!!
        assertEquals(listOf(1), btn.buttonBits)
    }
}
