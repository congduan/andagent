package com.dc.andagent.usb

import java.util.Locale

/**
 * R158：USB HID 1.11 报告描述符概要解析（纯 JVM，无 Android 依赖）。
 * 只解析描述符结构中的 item 前缀、Global/Local 状态与 Main 累加位长，
 * 不解释用法语义；用于判断顶层 Application collection 是键盘/鼠标/消费类，
 * 以及每个 Report ID 的输入/输出/特征报告位长。
 */
data class HidReportBits(
    val inputBits: Int = 0,
    val outputBits: Int = 0,
    val featureBits: Int = 0,
)

data class HidDescriptor(
    val usagePage: Int,
    val usage: Int,
    val reports: Map<Int, HidReportBits>,
    val hasReportIds: Boolean,
    val itemCount: Int,
) {
    val isKeyboard: Boolean get() = usagePage == 0x01 && usage == 0x06
    val isMouse: Boolean get() = usagePage == 0x01 && usage == 0x02
    val isConsumer: Boolean get() = usagePage == 0x0C
}

object HidReportDescriptor {
    private const val MAX_BYTES = 4096

    fun parse(bytes: ByteArray): HidDescriptor? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null

        var usagePage = 0L
        var reportSize = 0L
        var reportCount = 0L
        var reportId = 0L
        var firstUsageId: Int? = null
        var firstUsagePage: Int? = null
        var collectionDepth = 0
        var topUsagePage = -1
        var topUsage = -1
        var hasReportIds = false
        var itemCount = 0
        val globalStack = ArrayList<LongArray>()
        val inputBits = LinkedHashMap<Int, Int>()
        val outputBits = LinkedHashMap<Int, Int>()
        val featureBits = LinkedHashMap<Int, Int>()

        var i = 0
        while (i < bytes.size) {
            val prefix = bytes[i].toInt() and 0xFF
            // 长 item：0xFE，后跟 dataSize、longTag，再跳过 dataSize 字节（保留但不解析）。
            if (prefix == 0xFE) {
                if (i + 2 >= bytes.size) return null
                val dataSize = bytes[i + 1].toInt() and 0xFF
                i += 3
                if (i + dataSize > bytes.size) return null
                i += dataSize
                itemCount++
                continue
            }

            val bSize = prefix and 0x03
            val dataLen = when (bSize) {
                0 -> 0
                1 -> 1
                2 -> 2
                else -> 4
            }
            if (i + 1 + dataLen > bytes.size) return null
            var data = 0L
            for (k in 0 until dataLen) {
                data = data or ((bytes[i + 1 + k].toLong() and 0xFF) shl (8 * k))
            }
            if (data > 0xFFFFFFFFL) return null
            val bType = (prefix shr 2) and 0x03
            val bTag = (prefix shr 4) and 0x0F
            i += 1 + dataLen
            itemCount++

            when (bType) {
                0 -> { // Main
                    when (bTag) {
                        8, 9, 11 -> {
                            val bits: Long = if (reportSize == 0L || reportCount == 0L) {
                                0L
                            } else {
                                if (reportSize > Int.MAX_VALUE.toLong() / reportCount) return null
                                reportSize * reportCount
                            }
                            val target = when (bTag) {
                                8 -> inputBits
                                9 -> outputBits
                                else -> featureBits
                            }
                            val key = reportId.toInt()
                            val sum = (target[key] ?: 0).toLong() + bits
                            if (sum > Int.MAX_VALUE) return null
                            target[key] = sum.toInt()
                        }
                        10 -> { // Collection
                            // Collection type 占据数据字节完整值（0 Physical / 1 Application / 2 Logical /
                            // 3 Report / 4 Named Array / 5 Usage Switch / 6 Usage Modifier），
                            // 不能只取低 2 位，否则 0x05 Usage Switch 会被误判为 Application。
                            if (collectionDepth == 0 && data == 1L && topUsagePage == -1) {
                                // 顶层 Application collection：Usage Page 取当时 Global 值；
                                // 32 位扩展 Usage 自带 page 时优先采用其 page（HID 1.11 语义覆盖全局 page）。
                                topUsagePage = firstUsagePage ?: usagePage.toInt()
                                val u = firstUsageId
                                topUsage = if (u != null) u and 0xFFFF else -1
                            }
                            collectionDepth++
                        }
                        12 -> { // End Collection
                            if (collectionDepth == 0) return null
                            collectionDepth--
                        }
                    }
                    // 每个 Main item 处理完后清空 Local 状态。
                    firstUsageId = null
                    firstUsagePage = null
                }
                1 -> { // Global
                    when (bTag) {
                        0 -> {
                            if (data > 0xFFFFL) return null
                            usagePage = data
                        }
                        7 -> reportSize = data
                        8 -> {
                            if (data > 255L) return null
                            reportId = data
                            hasReportIds = true
                        }
                        9 -> reportCount = data
                        10 -> { // Push
                            if (globalStack.size >= 32) return null
                            globalStack.add(longArrayOf(usagePage, reportSize, reportCount, reportId))
                        }
                        11 -> { // Pop
                            if (globalStack.isEmpty()) return null
                            val saved = globalStack.removeAt(globalStack.size - 1)
                            usagePage = saved[0]
                            reportSize = saved[1]
                            reportCount = saved[2]
                            reportId = saved[3]
                        }
                    }
                }
                2 -> { // Local
                    if (bTag == 0 && firstUsageId == null) {
                        if (dataLen == 4) {
                            firstUsagePage = ((data shr 16) and 0xFFFF).toInt()
                            firstUsageId = (data and 0xFFFF).toInt()
                        } else {
                            firstUsagePage = usagePage.toInt()
                            firstUsageId = (data and 0xFFFF).toInt()
                        }
                    }
                    // tag 1/2 为 usage min/max，跳过不报错。
                }
            }
        }
        if (collectionDepth != 0) return null

        val ids = LinkedHashSet<Int>()
        ids.addAll(inputBits.keys)
        ids.addAll(outputBits.keys)
        ids.addAll(featureBits.keys)
        val reports = LinkedHashMap<Int, HidReportBits>()
        for (id in ids) {
            reports[id] = HidReportBits(
                inputBits = inputBits[id] ?: 0,
                outputBits = outputBits[id] ?: 0,
                featureBits = featureBits[id] ?: 0,
            )
        }
        return HidDescriptor(
            usagePage = topUsagePage,
            usage = topUsage,
            reports = reports,
            hasReportIds = hasReportIds,
            itemCount = itemCount,
        )
    }
}

/** 键盘 Boot 报告解码结果：修饰键名、原始 HID 用法码、键名、是否 ErrorRollOver。 */
data class DecodedKeys(
    val modifiers: List<String>,
    val keyCodes: List<Int>,
    val keys: List<String>,
    val rollover: Boolean,
)

/**
 * USB HID 1.11 Appendix B.1 Boot Keyboard 报告解码（8 字节）与 Usage Page 0x07 键名映射。
 */
object HidKeyboard {
    private val MODIFIER_NAMES = listOf(
        "LeftCtrl", "LeftShift", "LeftAlt", "LeftGUI",
        "RightCtrl", "RightShift", "RightAlt", "RightGUI",
    )

    fun decodeBoot(report: ByteArray, offset: Int = 0): DecodedKeys? {
        if (offset < 0 || offset > report.size - 8) return null
        val modByte = report[offset].toInt() and 0xFF
        val modifiers = ArrayList<String>()
        for (bit in 0 until 8) {
            if ((modByte and (1 shl bit)) != 0) modifiers.add(MODIFIER_NAMES[bit])
        }
        val rawKeys = IntArray(6) { k -> report[offset + 2 + k].toInt() and 0xFF }
        // 6 个键码全为 0x01（ErrorRollOver）表示按键冲突/滚键，不输出具体键码。
        if (rawKeys.all { it == 0x01 }) {
            return DecodedKeys(modifiers, emptyList(), emptyList(), true)
        }
        val keyCodes = rawKeys.filter { it != 0 }
        val keys = keyCodes.map { keyName(it) }
        return DecodedKeys(modifiers, keyCodes, keys, false)
    }

    fun keyName(code: Int): String = when (code) {
        in 0x04..0x1D -> ('a' + (code - 0x04)).toString()
        in 0x1E..0x27 -> ((code - 0x1E + 1) % 10).toString()
        0x28 -> "Enter"
        0x29 -> "Esc"
        0x2A -> "Backspace"
        0x2B -> "Tab"
        0x2C -> "Space"
        0x2D -> "Minus"
        0x2E -> "Equal"
        0x2F -> "LeftBracket"
        0x30 -> "RightBracket"
        0x31 -> "Backslash"
        0x32 -> "NonUsHash"
        0x33 -> "Semicolon"
        0x34 -> "Quote"
        0x35 -> "Grave"
        0x36 -> "Comma"
        0x37 -> "Period"
        0x38 -> "Slash"
        0x39 -> "CapsLock"
        in 0x3A..0x45 -> "F${code - 0x3A + 1}"
        0x46 -> "PrintScreen"
        0x47 -> "ScrollLock"
        0x48 -> "Pause"
        0x49 -> "Insert"
        0x4A -> "Home"
        0x4B -> "PageUp"
        0x4C -> "Delete"
        0x4D -> "End"
        0x4E -> "PageDown"
        0x4F -> "Right"
        0x50 -> "Left"
        0x51 -> "Down"
        0x52 -> "Up"
        0x53 -> "NumLock"
        0x54 -> "KeypadSlash"
        0x55 -> "KeypadStar"
        0x56 -> "KeypadMinus"
        0x57 -> "KeypadPlus"
        0x58 -> "KeypadEnter"
        in 0x59..0x61 -> "Keypad${code - 0x59 + 1}"
        0x62 -> "Keypad0"
        0x63 -> "KeypadDot"
        0x64 -> "NonUsBackslash"
        0x65 -> "Application"
        0x66 -> "Power"
        0x67 -> "KeypadEqual"
        in 0x68..0x73 -> "F${code - 0x68 + 13}"
        else -> "usage_0x%02X".format(Locale.ROOT, code)
    }

    /** 多重集差：pressed = cur 相对 prev 多出的键码（保序），released = prev 相对 cur 多出的键码（保序）。 */
    fun diff(prev: List<Int>, cur: List<Int>): Pair<List<Int>, List<Int>> {
        val prevCounts = HashMap<Int, Int>()
        for (c in prev) prevCounts[c] = (prevCounts[c] ?: 0) + 1
        val pressed = ArrayList<Int>()
        for (c in cur) {
            val n = prevCounts[c] ?: 0
            if (n > 0) prevCounts[c] = n - 1 else pressed.add(c)
        }
        val curCounts = HashMap<Int, Int>()
        for (c in cur) curCounts[c] = (curCounts[c] ?: 0) + 1
        val released = ArrayList<Int>()
        for (c in prev) {
            val n = curCounts[c] ?: 0
            if (n > 0) curCounts[c] = n - 1 else released.add(c)
        }
        return pressed to released
    }
}

/** 一条 Boot 键盘流报告：无效短报告 decoded 为 null 且 invalid=true，不更新差分状态。 */
data class StreamReport(
    val decoded: DecodedKeys?,
    val pressed: List<Int>,
    val released: List<Int>,
    val invalid: Boolean,
)

/** 有状态的 Boot 键盘报告流：rollover 与无效短报告不更新上一次有效键码集合。 */
class HidKeyboardStream {
    private var prevKeyCodes: List<Int> = emptyList()

    fun reset() {
        prevKeyCodes = emptyList()
    }

    fun accept(report: ByteArray, len: Int = report.size): StreamReport {
        if (len < 8 || len > report.size) {
            return StreamReport(null, emptyList(), emptyList(), true)
        }
        val decoded = HidKeyboard.decodeBoot(report.copyOf(len), 0)
            ?: return StreamReport(null, emptyList(), emptyList(), true)
        if (decoded.rollover) {
            return StreamReport(decoded, emptyList(), emptyList(), false)
        }
        val (pressed, released) = HidKeyboard.diff(prevKeyCodes, decoded.keyCodes)
        prevKeyCodes = decoded.keyCodes
        return StreamReport(decoded, pressed, released, false)
    }
}

/**
 * HID 类控制请求（HID 1.11 §7.2）的 wValue 编码与 IDLE 恢复计划（纯 JVM，便于单测）。
 * SET_IDLE/GET_IDLE 的 wValue 低字节是 Report ID、高字节是 duration（4ms 单位），
 * 传错字节序会把 duration 当成 Report ID。
 */
object HidControl {
    /** 单次调用最多回读/恢复的 Report ID 数量上限（防止描述符声明海量 Report ID 导致窗口被控制请求占满）。 */
    const val MAX_IDLE_IDS = 16

    /** GET_IDLE 的 wValue 低字节：要查询的 Report ID（0 表示设备默认/全部）。 */
    fun getIdleValue(reportId: Int): Int = reportId and 0xFF

    /** SET_IDLE 的 wValue：高字节 duration，低字节 Report ID。 */
    fun setIdleValue(duration: Int, reportId: Int): Int =
        ((duration and 0xFF) shl 8) or (reportId and 0xFF)

    /**
     * 需要回读/恢复 IDLE 的 Report ID 列表：
     * - 描述符未知（解析失败/未取到）→ 空列表（不修改 IDLE）；
     * - 明确无 Report ID → [0]（SET_IDLE/GET_IDLE 的 Report ID 0 表示设备默认/全部报告）；
     * - 有 Report ID → 取描述符中的 Report ID（1..255，去重升序，最多 16 个）；没有合法 ID 时返回空列表，
     *   避免用 Report ID 0 的「全部报告」语义覆盖未知的逐 ID 原值。
     */
    fun idleReportIds(descriptorKnown: Boolean, hasReportIds: Boolean, reportIds: Collection<Int>): List<Int> {
        if (!descriptorKnown) return emptyList()
        if (!hasReportIds) return listOf(0)
        return reportIds.filter { it in 1..255 }.distinct().sorted().take(MAX_IDLE_IDS)
    }
}
