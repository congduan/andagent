package com.dc.andagent.usb

import java.util.Locale

/** R159：HID 输入报告的高层类别（与 ble_hid_read 输出 kind 字段一致）。 */
enum class ReportKind(val wire: String) {
    KEYBOARD("keyboard"),
    CONSUMER("consumer"),
    BUTTONS("buttons"),
    MOUSE("mouse"),
    OTHER("other"),
}

/**
 * 一个有序 Usage 区段：显式 Usage 为 length=1；Usage Minimum..Maximum 为
 * length = max - min + 1。区段按描述符出现顺序保存，解码按区段累加长度定位索引，
 * 不压缩、不截断、不重排索引。
 */
data class UsageSegment(
    val min: Int,
    val length: Int,
    val page: Int,
)

/**
 * 一个 Input/Output/Feature Main item 生成的字段布局。
 * [bitOffset] 是相对同一 reportId + reportType 报告载荷起始位的累计位偏移。
 * [bitSize] 是单个元素的位宽，[count] 是元素个数；总位宽 = bitSize * count。
 * [usages] 仅用于诊断/测试：按描述符 Local 顺序展开的截断列表（受 256 / count 上限保护），
 * 解码不使用该字段，也不使用 [usageMin]/[usageMax] 回退。
 * [usageSegments] 是完整有序 Usage 区段（显式 Usage 与完整 Usage Minimum/Maximum 区间），
 * 解码只按区段累加长度定位索引。
 * [usagePages] 是该字段所有 usage 项的 page 集合；大小 > 1 表示跨页字段，整条报告退化 raw。
 * [usageTotalLength] 是区段总长度（Long 累加防溢出，> 65536 视为无法完整表示并退化 raw）。
 * [usageMin]/[usageMax] 仅保留作诊断/既有布局测试用途，不参与解码。
 * [hasExplicitUsages] 标记 Local 是否包含显式 Usage item（仅诊断用途）。
 */
data class HidReportField(
    val reportId: Int,
    val reportType: Int,
    val bitOffset: Int,
    val bitSize: Int,
    val count: Int,
    val usagePage: Int,
    val usages: List<Int>,
    val isVariable: Boolean,
    val isConstant: Boolean,
    val isRelative: Boolean,
    val usageMin: Int? = null,
    val usageMax: Int? = null,
    /** 该字段生效的 Logical Minimum（有符号，array 字段的索引基准：index = 报告值 - logicalMin）。 */
    val logicalMin: Long = 0L,
    val logicalMax: Long = 0L,
    val hasExplicitUsages: Boolean = false,
    val usageSegments: List<UsageSegment> = emptyList(),
    val usagePages: Set<Int> = emptySet(),
    val usageTotalLength: Long = 0L,
)

/**
 * HID 1.11 报告描述符字段级布局（纯 JVM，无 Android 依赖）。
 * 解析 item 前缀、Global/Local 状态与 Main 字段，Input/Output/Feature 的位偏移独立累计。
 */
class HidReportLayout(
    val fields: List<HidReportField>,
    val hasReportIds: Boolean,
) {
    val inputReportIds: List<Int> =
        fields.asSequence()
            .filter { it.reportType == REPORT_TYPE_INPUT }
            .map { it.reportId }
            .distinct()
            .sorted()
            .toList()

    fun inputFields(reportId: Int): List<HidReportField> =
        fields.filter { it.reportType == REPORT_TYPE_INPUT && it.reportId == reportId }

    fun maxInputBits(reportId: Int): Int {
        var total = 0L
        for (f in fields) {
            if (f.reportType == REPORT_TYPE_INPUT && f.reportId == reportId) {
                total += f.bitSize.toLong() * f.count.toLong()
            }
        }
        return if (total > Int.MAX_VALUE) Int.MAX_VALUE else total.toInt()
    }

    /** 按 Input 字段的 usagePage/usage 判定该 reportId 的类别（优先级 keyboard > consumer > buttons > mouse > other）。 */
    fun inputKind(reportId: Int): ReportKind {
        val fs = fields.filter {
            it.reportType == REPORT_TYPE_INPUT && it.reportId == reportId && !it.isConstant
        }
        if (fs.any { it.usagePage == 0x07 }) return ReportKind.KEYBOARD
        if (fs.any { it.usagePage == 0x0C }) return ReportKind.CONSUMER
        if (fs.any { it.usagePage == 0x09 }) return ReportKind.BUTTONS
        if (fs.any {
                it.usagePage == 0x01 && it.isRelative &&
                    (fieldHasUsage(it, 0x30) || fieldHasUsage(it, 0x31))
            }
        ) {
            return ReportKind.MOUSE
        }
        return ReportKind.OTHER
    }

    /**
     * 该 reportId 是否含当前解码器不支持的 INPUT 字段布局（constant 字段忽略）：
     * - 跨 Usage Page 字段（usagePages.size > 1）；
     * - Usage 区段总长超上限（usageTotalLength > 65536）；
     * - usagePage == 0x09 且不是 (isVariable && bitSize == 1)（Button Array、非 1 位 Button Variable 等）；
     * - usagePage 不在 {0x07, 0x0C, 0x09} 内（含 0x01 鼠标轴、0xFFxx 厂商页、扩展 Usage 带来的 0x0000 页等）；
     * - usageSegments 为空（字段没有任何 Usage，无法映射）；
     * - 键盘/消费类页 Variable 且位宽 > 1；
     * - 键盘页 Array 且位宽 != 8；
     * - 键盘/消费类页 Array 且带负 Logical Minimum 时位宽不在 {8,16,32}（无法做确定位宽的补码符号扩展）；
     * - INPUT 非 constant 字段位宽 > 62（HidReportDecoder.bits 的位读取上限为 62 位，超宽字段无法读取）。
     * 调用方应退化为原始十六进制，不得当作「无按键」静默成功。
     */
    fun unsupportedInput(reportId: Int): Boolean = fields.any { f ->
        f.reportType == REPORT_TYPE_INPUT && f.reportId == reportId && !f.isConstant && (
            f.usagePages.size > 1 ||
                f.usageTotalLength > MAX_USAGE_TOTAL_LENGTH ||
                (f.usagePage == 0x09 && !(f.isVariable && f.bitSize == 1)) ||
                (f.usagePage != 0x07 && f.usagePage != 0x0C && f.usagePage != 0x09) ||
                f.usageSegments.isEmpty() ||
                ((f.usagePage == 0x07 || f.usagePage == 0x0C) && f.isVariable && f.bitSize > 1) ||
                (f.usagePage == 0x07 && !f.isVariable && f.bitSize != 8) ||
                ((f.usagePage == 0x07 || f.usagePage == 0x0C) && !f.isVariable &&
                    f.logicalMin < 0 && f.bitSize != 8 && f.bitSize != 16 && f.bitSize != 32) ||
                f.bitSize > 62
            )
    }

    private fun fieldHasUsage(field: HidReportField, usage: Int): Boolean =
        field.usageSegments.any { seg ->
            usage >= seg.min && usage.toLong() < seg.min.toLong() + seg.length.toLong()
        }

    companion object {
        const val REPORT_TYPE_INPUT = 1
        const val REPORT_TYPE_OUTPUT = 2
        const val REPORT_TYPE_FEATURE = 3

        private const val MAX_BYTES = 4096
        private const val MAX_REPORT_BITS = 65536L
        private const val MAX_PUSH_DEPTH = 32
        private const val MAX_USAGE_RANGE_EXPAND = 256L
        private const val MAX_USAGE_TOTAL_LENGTH = 65536L

        private class GlobalState(
            var usagePage: Int = 0,
            var reportSize: Long = 0,
            var reportId: Int = 0,
            var reportCount: Long = 0,
            var logicalMin: Long = 0,
            var logicalMax: Long = 0,
        ) {
            fun copy(): GlobalState =
                GlobalState(usagePage, reportSize, reportId, reportCount, logicalMin, logicalMax)
        }

        private class LocalUsageEntry(
            val page: Int,
            val min: Int,
            val max: Int,
            val isRange: Boolean,
        )

        fun parse(bytes: ByteArray): HidReportLayout? {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null

            val global = GlobalState()
            val globalStack = ArrayList<GlobalState>()
            val localTokens = ArrayList<LocalUsageEntry>()
            val localPages = HashSet<Int>()
            var localUsageMin: Pair<Int, Int>? = null
            var localUsageMax: Pair<Int, Int>? = null
            var pendingRangeMin: Pair<Int, Int>? = null

            val fields = ArrayList<HidReportField>()
            val bitOffsets = HashMap<Long, Long>()
            var collectionDepth = 0
            var hasReportIds = false

            var i = 0
            while (i < bytes.size) {
                val prefix = bytes[i].toInt() and 0xFF
                // 长 item：0xFE + bDataSize + bLongItemTag + data；跳过数据但不解析。
                if (prefix == 0xFE) {
                    if (i + 2 >= bytes.size) return null
                    val dataSize = bytes[i + 1].toInt() and 0xFF
                    i += 3
                    if (i + dataSize > bytes.size) return null
                    i += dataSize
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
                val bType = (prefix shr 2) and 0x03
                val bTag = (prefix shr 4) and 0x0F
                i += 1 + dataLen

                when (bType) {
                    0 -> { // Main
                        when (bTag) {
                            8, 9, 11 -> { // Input / Output / Feature
                                if (global.reportSize == 0L && global.reportCount > 0L) return null
                                if (global.reportSize > MAX_REPORT_BITS || global.reportCount > MAX_REPORT_BITS) {
                                    return null
                                }
                                val reportType = when (bTag) {
                                    8 -> REPORT_TYPE_INPUT
                                    9 -> REPORT_TYPE_OUTPUT
                                    else -> REPORT_TYPE_FEATURE
                                }
                                val totalBits = global.reportSize * global.reportCount
                                val key = (global.reportId.toLong() shl 8) or reportType.toLong()
                                val prevOffset = bitOffsets[key] ?: 0L
                                val nextOffset = prevOffset + totalBits
                                if (nextOffset > MAX_REPORT_BITS) return null
                                bitOffsets[key] = nextOffset

                                val explicitEntries = localTokens.filter { !it.isRange }
                                val hasExplicitUsages = explicitEntries.isNotEmpty()
                                val page: Int = when {
                                    hasExplicitUsages -> explicitEntries[0].page
                                    localUsageMin != null -> localUsageMin!!.first
                                    localUsageMax != null -> localUsageMax!!.first
                                    else -> global.usagePage
                                }
                                val usages = buildUsages(localTokens, global.reportCount)
                                val usageSegments = buildUsageSegments(localTokens)
                                val usageTotalLength = computeUsageTotalLength(usageSegments)
                                val usagePages = localPages.toSet()
                                val completeRange = localTokens.lastOrNull { it.isRange }
                                val rangeMin: Int? = completeRange?.min
                                    ?: if (!hasExplicitUsages) localUsageMin?.second else null
                                val rangeMax: Int? = completeRange?.max
                                    ?: if (!hasExplicitUsages) localUsageMax?.second else null

                                val flags = data.toInt()
                                fields.add(
                                    HidReportField(
                                        reportId = global.reportId,
                                        reportType = reportType,
                                        bitOffset = prevOffset.toInt(),
                                        bitSize = global.reportSize.toInt(),
                                        count = global.reportCount.toInt(),
                                        usagePage = page,
                                        usages = usages,
                                        isVariable = (flags and 0x02) != 0,
                                        isConstant = (flags and 0x01) != 0,
                                        isRelative = (flags and 0x04) != 0,
                                        usageMin = rangeMin,
                                        usageMax = rangeMax,
                                        logicalMin = global.logicalMin,
                                        logicalMax = global.logicalMax,
                                        hasExplicitUsages = hasExplicitUsages,
                                        usageSegments = usageSegments,
                                        usagePages = usagePages,
                                        usageTotalLength = usageTotalLength,
                                    ),
                                )
                            }
                            10 -> { // Collection
                                collectionDepth++
                            }
                            12 -> { // End Collection
                                if (collectionDepth == 0) return null
                                collectionDepth--
                            }
                        }
                        // 每个 Main item 后清空 Local 状态。
                        localTokens.clear()
                        localPages.clear()
                        localUsageMin = null
                        localUsageMax = null
                        pendingRangeMin = null
                    }
                    1 -> { // Global
                        when (bTag) {
                            0 -> { // Usage Page
                                if (data > 0xFFFFL) return null
                                global.usagePage = data.toInt()
                            }
                            1 -> { // Logical Minimum（有符号：1/2/4 字节按补码符号扩展）
                                global.logicalMin = signedValue(data, dataLen)
                            }
                            2 -> { // Logical Maximum（有符号）
                                global.logicalMax = signedValue(data, dataLen)
                            }
                            7 -> { // Report Size
                                global.reportSize = data
                            }
                            8 -> { // Report ID
                                if (data > 255L) return null
                                global.reportId = data.toInt()
                                hasReportIds = true
                            }
                            9 -> { // Report Count
                                global.reportCount = data
                            }
                            10 -> { // Push
                                if (globalStack.size >= MAX_PUSH_DEPTH) return null
                                globalStack.add(global.copy())
                            }
                            11 -> { // Pop
                                if (globalStack.isEmpty()) return null
                                val saved = globalStack.removeAt(globalStack.size - 1)
                                global.usagePage = saved.usagePage
                                global.reportSize = saved.reportSize
                                global.reportId = saved.reportId
                                global.reportCount = saved.reportCount
                                global.logicalMin = saved.logicalMin
                                global.logicalMax = saved.logicalMax
                            }
                            else -> { /* Logical/Physical/Unit 等按 bSize 泛化消费，不影响字段布局 */ }
                        }
                    }
                    2 -> { // Local
                        when (bTag) {
                            0 -> { // Usage
                                val u = parseUsage(data, dataLen, global.usagePage)
                                localTokens.add(LocalUsageEntry(u.first, u.second, u.second, false))
                                localPages.add(u.first)
                            }
                            1 -> { // Usage Minimum
                                val u = parseUsage(data, dataLen, global.usagePage)
                                localUsageMin = u
                                pendingRangeMin = u
                                localPages.add(u.first)
                            }
                            2 -> { // Usage Maximum：与紧邻的 Usage Minimum 配对，按出现顺序展开区间
                                val u = parseUsage(data, dataLen, global.usagePage)
                                localUsageMax = u
                                localPages.add(u.first)
                                val minU = pendingRangeMin
                                if (minU != null) {
                                    localTokens.add(
                                        LocalUsageEntry(minU.first, minU.second, u.second, true),
                                    )
                                    pendingRangeMin = null
                                }
                            }
                            else -> { /* 其余 Local item 忽略 */ }
                        }
                    }
                }
            }

            if (collectionDepth != 0) return null
            return HidReportLayout(fields = fields, hasReportIds = hasReportIds)
        }

        private fun signedValue(data: Long, dataLen: Int): Long = when (dataLen) {
            1 -> data.toByte().toLong()
            2 -> data.toShort().toLong()
            4 -> data.toInt().toLong()
            else -> 0L
        }

        /**
         * 按数据长度解释 Usage（HID 1.11 §6.2.2.8）：4 字节数据一律是 32 位扩展 Usage，
         * 高 16 位为 Usage Page（可为 0，不得因数值小就当作继承 currentPage 的短 Usage）。
         */
        private fun parseUsage(data: Long, dataLen: Int, currentPage: Int): Pair<Int, Int> {
            return if (dataLen == 4) {
                val page = ((data shr 16) and 0xFFFF).toInt()
                val usage = (data and 0xFFFF).toInt()
                page to usage
            } else {
                currentPage to (data and 0xFFFF).toInt()
            }
        }

        /**
         * 按描述符出现顺序生成完整 Usage 区段：显式 Usage 为长度 1 的区段，
         * Usage Minimum..Maximum 为长度 max-min+1 的区段（max < min 视为不完整忽略）。
         * 区段不做任何截断/压缩，索引语义与描述符展开完全一致。
         */
        private fun buildUsageSegments(tokens: List<LocalUsageEntry>): List<UsageSegment> {
            if (tokens.isEmpty()) return emptyList()
            val out = ArrayList<UsageSegment>(tokens.size)
            for (t in tokens) {
                if (!t.isRange) {
                    out.add(UsageSegment(t.min, 1, t.page))
                    continue
                }
                if (t.max < t.min) continue
                val length = t.max.toLong() - t.min.toLong() + 1L
                out.add(UsageSegment(t.min, length.toInt(), t.page))
            }
            return out
        }

        /** 用 Long 累加区段总长度并防溢出；超过 65536 时返回 65537（标记为无法完整表示）。 */
        private fun computeUsageTotalLength(segments: List<UsageSegment>): Long {
            var total = 0L
            for (seg in segments) {
                val len = seg.length.toLong()
                if (total > MAX_USAGE_TOTAL_LENGTH - len) return MAX_USAGE_TOTAL_LENGTH + 1L
                total += len
            }
            return total
        }

        /**
         * 仅用于诊断/测试：按 Local 状态出现顺序展开 usage 列表的截断版本（解码不使用）。
         * 显式 Usage 原样追加，完整 Usage Minimum/Maximum 区间按顺序展开。区间展开受保护：
         * 纯范围最多 min(256, reportCount) 项；与显式 Usage 混合时最多占用 256 项剩余预算。
         */
        private fun buildUsages(tokens: List<LocalUsageEntry>, reportCount: Long): List<Int> {
            if (tokens.isEmpty()) return emptyList()
            val explicitCount = tokens.count { !it.isRange }
            val rangeCap = if (explicitCount > 0) {
                (MAX_USAGE_RANGE_EXPAND - explicitCount.toLong()).coerceAtLeast(0L)
            } else {
                minOf(MAX_USAGE_RANGE_EXPAND, reportCount.coerceAtLeast(0L))
            }
            val out = ArrayList<Int>()
            var expandedRanges = 0L
            for (t in tokens) {
                if (!t.isRange) {
                    out.add(t.min)
                    continue
                }
                if (t.max < t.min) continue
                val rangeLen = t.max.toLong() - t.min.toLong() + 1L
                val remaining = rangeCap - expandedRanges
                if (remaining <= 0L) continue
                val count = minOf(rangeLen, remaining)
                for (k in 0L until count) {
                    out.add(t.min + k.toInt())
                }
                expandedRanges += count
            }
            return out
        }
    }
}

/** 一条输入报告的解码结果（payload 不含 Report ID 字节）。 */
data class DecodedReport(
    val kind: ReportKind,
    val modifiers: List<String>,
    val keyCodes: List<Int>,
    val keyNames: List<String>,
    val consumerUsages: List<Int>,
    val buttonBits: List<Int>,
    val rollover: Boolean,
)

/** HID 报告字段解码：按 LSB-first 位序读取无符号位域，并提取键盘/消费类/按钮语义。 */
object HidReportDecoder {
    private val MODIFIER_NAMES = listOf(
        "LeftCtrl", "LeftShift", "LeftAlt", "LeftGUI",
        "RightCtrl", "RightShift", "RightAlt", "RightGUI",
    )

    /**
     * 从 [payload] 的第 [offset] 位起读取 [size] 位无符号整数（HID 报告位从 LSB 开始打包）。
     * 越界或非法参数返回 0，不抛异常。
     */
    fun bits(payload: ByteArray, offset: Int, size: Int): Long {
        if (offset < 0 || size <= 0 || size > 62) return 0L
        if (offset.toLong() + size.toLong() > payload.size.toLong() * 8L) return 0L
        var value = 0L
        for (k in 0 until size) {
            val bitPos = offset + k
            val byteVal = payload[bitPos ushr 3].toInt() and 0xFF
            if (((byteVal ushr (bitPos and 7)) and 1) != 0) {
                value = value or (1L shl k)
            }
        }
        return value
    }

    /**
     * 解码一条输入报告。payload 不含 Report ID 字节；长度不足 ceil(maxInputBits/8) 返回 null。
     * 更长载荷允许（只读取前部声明的位域）。
     */
    fun decode(layout: HidReportLayout, reportId: Int, payload: ByteArray): DecodedReport? {
        val fields = layout.inputFields(reportId).sortedBy { it.bitOffset }
        if (fields.isEmpty()) return null
        // 不支持的变量/数组布局 -> null（调用方退化为 raw，不静默返回空解码）
        if (layout.unsupportedInput(reportId)) return null
        val maxBits = layout.maxInputBits(reportId)
        val requiredBytes = (maxBits + 7) / 8
        if (payload.size < requiredBytes) return null

        val modifiers = ArrayList<String>()
        val consumerUsages = ArrayList<Int>()
        val buttonBits = ArrayList<Int>()
        val keyboardArrays = ArrayList<Pair<HidReportField, List<Long>>>()
        val variableKeyCodes = ArrayList<Int>()
        var rollover = false

        for (f in fields) {
            if (f.isConstant || f.bitSize <= 0 || f.count <= 0) continue
            when {
                f.usagePage == 0x07 && f.isVariable -> {
                    // 1 位变量键：0xE0..0xE7 是修饰键，其余是 NKRO 普通键。
                    if (f.bitSize != 1) continue
                    for (idx in 0 until f.count) {
                        val v = bits(payload, f.bitOffset + idx, 1)
                        if (v == 0L) continue
                        val usage = variableUsageAt(f, idx.toLong())?.second ?: continue
                        if (usage in 0xE0..0xE7) {
                            modifiers.add(MODIFIER_NAMES[usage - 0xE0])
                        } else if (usage != 0) {
                            variableKeyCodes.add(usage)
                        }
                    }
                }
                f.usagePage == 0x07 && !f.isVariable && f.bitSize == 8 -> {
                    val raw = ArrayList<Long>(f.count)
                    for (idx in 0 until f.count) {
                        raw.add(bits(payload, f.bitOffset + idx * 8, 8))
                    }
                    if (f.count >= 2 && raw.all { it == 0x01L }) {
                        rollover = true
                    }
                    keyboardArrays.add(f to raw)
                }
                f.usagePage == 0x0C && f.isVariable -> {
                    // 1 位变量消费类按键：位为 1 表示该 usage 按下。
                    if (f.bitSize != 1) continue
                    for (idx in 0 until f.count) {
                        val v = bits(payload, f.bitOffset + idx, 1)
                        if (v == 0L) continue
                        val usage = variableUsageAt(f, idx.toLong())?.second ?: continue
                        if (usage != 0) consumerUsages.add(usage)
                    }
                }
                f.usagePage == 0x0C && !f.isVariable -> {
                    for (idx in 0 until f.count) {
                        val rawBits = bits(payload, f.bitOffset + idx * f.bitSize, f.bitSize)
                        val raw = if (f.logicalMin < 0) signExtend(rawBits, f.bitSize) else rawBits
                        // 原始值 0 不一定是 usage 0：先按 logicalMin 映射，再过滤映射后的 usage 0
                        val usage = arrayUsage(f, raw)
                        if (usage != null && usage != 0) consumerUsages.add(usage)
                    }
                }
                f.usagePage == 0x09 && f.isVariable && f.bitSize == 1 -> {
                    for (idx in 0 until f.count) {
                        val v = bits(payload, f.bitOffset + idx, 1)
                        if (v != 0L) {
                            val usage = variableUsageAt(f, idx.toLong())?.second
                            buttonBits.add(usage ?: (idx + 1))
                        }
                    }
                }
            }
        }

        val keyCodes = ArrayList<Int>()
        if (!rollover) {
            for ((f, raw) in keyboardArrays) {
                for (v in raw) {
                    val signed = if (f.logicalMin < 0) signExtend(v, f.bitSize) else v
                    val usage = arrayUsage(f, signed) ?: continue
                    if (usage != 0) keyCodes.add(usage)
                }
            }
            keyCodes.addAll(variableKeyCodes)
        }
        val keyNames = keyCodes.map { HidKeyboard.keyName(it) }
        return DecodedReport(
            kind = layout.inputKind(reportId),
            modifiers = modifiers,
            keyCodes = keyCodes,
            keyNames = keyNames,
            consumerUsages = consumerUsages,
            buttonBits = buttonBits,
            rollover = rollover,
        )
    }

    /** Consumer Page (0x0C) 已核实 usage 名称；未知值格式化为 consumer_0xNNNN（大写 4 位十六进制）。 */
    fun consumerName(usage: Int): String = when (usage) {
        0x0030 -> "Power"
        0x0040 -> "Menu"
        0x006F -> "Brightness Increment"
        0x0070 -> "Brightness Decrement"
        0x00B0 -> "Play"
        0x00B1 -> "Pause"
        0x00B2 -> "Record"
        0x00B3 -> "Fast Forward"
        0x00B4 -> "Rewind"
        0x00B5 -> "Scan Next Track"
        0x00B6 -> "Scan Previous Track"
        0x00B7 -> "Stop"
        0x00B8 -> "Eject"
        0x00CD -> "Play/Pause"
        0x00E2 -> "Mute"
        0x00E9 -> "Volume Increment"
        0x00EA -> "Volume Decrement"
        0x0192 -> "Calculator"
        0x0194 -> "Local Machine Browser"
        0x0196 -> "Internet Browser"
        0x0221 -> "AC Search"
        0x0222 -> "AC Go To"
        0x0223 -> "AC Home"
        0x0224 -> "AC Back"
        0x0225 -> "AC Forward"
        0x0226 -> "AC Stop"
        0x0227 -> "AC Refresh"
        0x0228 -> "AC Bookmarks"
        else -> "consumer_0x%04X".format(Locale.ROOT, usage)
    }

    /** 按字段位宽做二补码符号扩展（bits() 返回无符号位域值）。 */
    private fun signExtend(raw: Long, bitSize: Int): Long {
        if (bitSize <= 0 || bitSize >= 64) return raw
        val shift = 64 - bitSize
        return (raw shl shift) shr shift
    }

    /**
     * 按 [HidReportField.usageSegments] 的顺序累加区段长度定位索引，返回 (page, usage)。
     * 不压缩/截断/重排索引；index < 0 或超出区段总长返回 null。
     */
    private fun usageAt(f: HidReportField, index: Long): Pair<Int, Int>? {
        if (index < 0) return null
        var remaining = index
        for (seg in f.usageSegments) {
            val len = seg.length.toLong()
            if (remaining < len) {
                return seg.page to (seg.min.toLong() + remaining).toInt()
            }
            remaining -= len
        }
        return null
    }

    /**
     * Variable 字段逐元素 Usage 映射：HID 1.11 §6.2.2.8 要求 Local Usage 数量少于 Report Count 时，
     * 剩余控件**复用最后一个 Usage**（例如 Count=2 只声明 Usage 0xCD 时，两位都映射到 0xCD）。
     * 未声明任何 Usage（区段为空）时返回 null，由调用方按既有口径处理；Array 字段不使用本方法
     * （Array 越界索引仍是非法值，返回 null）。
     */
    private fun variableUsageAt(f: HidReportField, index: Long): Pair<Int, Int>? {
        if (f.usageSegments.isEmpty()) return null
        usageAt(f, index)?.let { return it }
        val last = f.usageSegments.last()
        return last.page to (last.min.toLong() + last.length.toLong() - 1L).toInt()
    }

    /**
     * array 字段的报告值是 usage 索引（index = 报告值 - logicalMin，HID 1.11 8.4/8.5）：
     * 按有序 Usage 区段（[HidReportField.usageSegments]）定位；越界返回 null。
     * 未声明任何 Local Usage 时沿用 Boot 键盘老口径回落为索引本身。
     * 不再使用诊断字段 usages / usageMin / usageMax 做回退。
     */
    private fun arrayUsage(f: HidReportField, raw: Long): Int? {
        val idx = raw - f.logicalMin
        if (idx < 0) return null
        if (f.usageSegments.isNotEmpty()) {
            return usageAt(f, idx)?.second
        }
        if (idx > 0xFFFFL) return null
        return idx.toInt()
    }
}

/** 一条有状态 HID 流报告：invalid/rollover 不更新上一次有效集合。 */
data class BleHidEvent(
    val decoded: DecodedReport?,
    val pressedKeys: List<Int>,
    val releasedKeys: List<Int>,
    val pressedConsumer: List<Int>,
    val releasedConsumer: List<Int>,
    val pressedButtons: List<Int>,
    val releasedButtons: List<Int>,
    val invalid: Boolean,
)

/** 有状态 HID 输入报告流：按 reportId 分别保存上一次有效的键码/消费类/按钮集合。 */
class BleHidStream(private val layout: HidReportLayout) {
    private data class PrevState(
        val keys: List<Int> = emptyList(),
        val consumer: List<Int> = emptyList(),
        val buttons: List<Int> = emptyList(),
    )

    private val prevByReport = HashMap<Int, PrevState>()

    fun reset() {
        prevByReport.clear()
    }

    fun accept(reportId: Int, payload: ByteArray): BleHidEvent {
        val decoded = HidReportDecoder.decode(layout, reportId, payload)
        if (decoded == null) {
            return BleHidEvent(
                decoded = null,
                pressedKeys = emptyList(),
                releasedKeys = emptyList(),
                pressedConsumer = emptyList(),
                releasedConsumer = emptyList(),
                pressedButtons = emptyList(),
                releasedButtons = emptyList(),
                invalid = true,
            )
        }
        if (decoded.rollover) {
            return BleHidEvent(
                decoded = decoded,
                pressedKeys = emptyList(),
                releasedKeys = emptyList(),
                pressedConsumer = emptyList(),
                releasedConsumer = emptyList(),
                pressedButtons = emptyList(),
                releasedButtons = emptyList(),
                invalid = false,
            )
        }
        val prev = prevByReport[reportId] ?: PrevState()
        val (pressedKeys, releasedKeys) = HidKeyboard.diff(prev.keys, decoded.keyCodes)
        val (pressedConsumer, releasedConsumer) = HidKeyboard.diff(prev.consumer, decoded.consumerUsages)
        val (pressedButtons, releasedButtons) = HidKeyboard.diff(prev.buttons, decoded.buttonBits)
        prevByReport[reportId] = PrevState(
            keys = decoded.keyCodes,
            consumer = decoded.consumerUsages,
            buttons = decoded.buttonBits,
        )
        return BleHidEvent(
            decoded = decoded,
            pressedKeys = pressedKeys,
            releasedKeys = releasedKeys,
            pressedConsumer = pressedConsumer,
            releasedConsumer = releasedConsumer,
            pressedButtons = pressedButtons,
            releasedButtons = releasedButtons,
            invalid = false,
        )
    }
}
