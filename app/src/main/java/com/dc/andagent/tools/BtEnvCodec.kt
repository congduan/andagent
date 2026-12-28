package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.Locale

/**
 * R160：BTHome v2 广播载荷解码器（纯 JVM，不依赖 Android，不抛异常）。
 * 字段定义逐条对照 /tmp/bthome.txt（https://bthome.io/format/）的五张对象表：
 * Sensor data / Binary Sensor data / Events / Device / Misc data。
 */
data class BthomeReading(
    /** 规格 object id，小写十六进制，如 "0x02"。 */
    val objectId: String,
    /** 规格 property 名归一化（小写、去括号、空格与点替换为下划线，同名追加 _2/_3）。 */
    val name: String,
    /** 数值为 BigDecimal（十进制精确），二进制传感器为 Boolean，文本/原始/枚举/事件为 String。 */
    val value: Any,
    val unit: String?,
    /** 同名分组基名（未加 `_2`/`_3` 后缀）；用于归并器按「最新一帧的同名组成员」替换旧帧。 */
    val group: String = "",
)

/**
 * 解析结果。[reason] 取值集合（契约，测试与说明均按此核对）：
 * `empty` / `version_not_2` / `encrypted` / `truncated` / `invalid_boolean` /
 * `invalid_length` / `unsupported_object` / `invalid_value`（枚举越界、事件 id 未知、
 * 文本字段非法 UTF-8 —— 均在简报列举之外显式补齐的「非法值」类别）。
 */
data class BthomeResult(
    val ok: Boolean,
    val reason: String? = null,
    val version: Int? = null,
    val encrypted: Boolean = false,
    val triggerBased: Boolean = false,
    val packetId: Int? = null,
    val measurements: List<BthomeReading> = emptyList(),
    val deviceTypeId: Int? = null,
    val firmware: String? = null,
    val unsupportedId: Int? = null,
    val truncated: Boolean = false,
    val invalidValueId: Int? = null,
    /**
     * 停止解析时尚未解析的字节数（从出错对象起始到载荷末尾，含出错对象自身）。
     * 仅含 Device Information 一个字节的载荷没有对象可解析，此时为 0（设备信息字节已消费）。
     */
    val bytesLeft: Int = 0,
)

object BthomeCodec {
    private class NumSpec(
        val id: Int,
        val name: String,
        val size: Int,
        val signed: Boolean,
        val factor: String,
        val unit: String?,
    )

    private val NUMERIC: Map<Int, NumSpec> = listOf(
        NumSpec(0x51, "acceleration", 2, false, "0.001", "m/s²"),
        NumSpec(0x63, "acceleration_signed", 4, true, "0.000001", "m/s²"),
        NumSpec(0x01, "battery", 1, false, "1", "%"),
        NumSpec(0x60, "channel", 1, false, "1", null),
        NumSpec(0x12, "co2", 2, false, "1", "ppm"),
        NumSpec(0x56, "conductivity", 2, false, "1", "µS/cm"),
        NumSpec(0x09, "count", 1, false, "1", null),
        NumSpec(0x3D, "count", 2, false, "1", null),
        NumSpec(0x3E, "count", 4, false, "1", null),
        NumSpec(0x59, "count", 1, true, "1", null),
        NumSpec(0x5A, "count", 2, true, "1", null),
        NumSpec(0x5B, "count", 4, true, "1", null),
        NumSpec(0x43, "current", 2, false, "0.001", "A"),
        NumSpec(0x5D, "current", 2, true, "0.001", "A"),
        NumSpec(0x08, "dewpoint", 2, true, "0.01", "°C"),
        NumSpec(0x5E, "direction", 2, false, "0.01", "°"),
        NumSpec(0x40, "distance_mm", 2, false, "1", "mm"),
        NumSpec(0x41, "distance_m", 2, false, "0.1", "m"),
        NumSpec(0x42, "duration", 3, false, "0.001", "s"),
        NumSpec(0x4D, "energy", 4, false, "0.001", "kWh"),
        NumSpec(0x0A, "energy", 3, false, "0.001", "kWh"),
        NumSpec(0x66, "frequency", 2, false, "0.01", "Hz"),
        NumSpec(0x4B, "gas", 3, false, "0.001", "m3"),
        NumSpec(0x4C, "gas", 4, false, "0.001", "m3"),
        NumSpec(0x52, "gyroscope", 2, false, "0.001", "°/s"),
        NumSpec(0x03, "humidity", 2, false, "0.01", "%"),
        NumSpec(0x2E, "humidity", 1, false, "1", "%"),
        NumSpec(0x05, "illuminance", 3, false, "0.01", "lx"),
        NumSpec(0x06, "mass_kg", 2, false, "0.01", "kg"),
        NumSpec(0x07, "mass_lb", 2, false, "0.01", "lb"),
        NumSpec(0x14, "moisture", 2, false, "0.01", "%"),
        NumSpec(0x2F, "moisture", 1, false, "1", "%"),
        NumSpec(0x0D, "pm2_5", 2, false, "1", "ug/m3"),
        NumSpec(0x0E, "pm10", 2, false, "1", "ug/m3"),
        NumSpec(0x0B, "power", 3, false, "0.01", "W"),
        NumSpec(0x5C, "power", 4, true, "0.01", "W"),
        NumSpec(0x5F, "precipitation", 2, false, "0.1", "mm"),
        NumSpec(0x04, "pressure", 3, false, "0.01", "hPa"),
        NumSpec(0x67, "progress", 1, false, "1", "%"),
        NumSpec(0x3F, "rotation", 2, true, "0.1", "°"),
        NumSpec(0x61, "rotational_speed", 2, false, "1", "rpm"),
        NumSpec(0x65, "settings_revision", 1, false, "1", null),
        NumSpec(0x44, "speed", 2, false, "0.01", "m/s"),
        NumSpec(0x62, "speed_signed", 4, true, "0.000001", "m/s"),
        NumSpec(0x57, "temperature", 1, true, "1", "°C"),
        NumSpec(0x58, "temperature", 1, true, "0.35", "°C"),
        NumSpec(0x45, "temperature", 2, true, "0.1", "°C"),
        NumSpec(0x02, "temperature", 2, true, "0.01", "°C"),
        NumSpec(0x13, "tvoc", 2, false, "1", "ug/m3"),
        NumSpec(0x0C, "voltage", 2, false, "0.001", "V"),
        NumSpec(0x4A, "voltage", 2, false, "0.1", "V"),
        NumSpec(0x4E, "volume", 4, false, "0.001", "L"),
        NumSpec(0x47, "volume", 2, false, "0.1", "L"),
        NumSpec(0x48, "volume", 2, false, "1", "mL"),
        NumSpec(0x55, "volume_storage", 4, false, "0.001", "L"),
        NumSpec(0x49, "volume_flow_rate", 2, false, "0.001", "m3/hr"),
        NumSpec(0x46, "uv_index", 1, false, "0.1", null),
        NumSpec(0x4F, "water", 4, false, "0.001", "L"),
    ).associateBy { it.id }

    private val BINARY: Map<Int, String> = mapOf(
        0x0F to "generic_boolean",
        0x10 to "power",
        0x11 to "opening",
        0x15 to "battery",
        0x16 to "battery_charging",
        0x17 to "carbon_monoxide",
        0x18 to "cold",
        0x19 to "connectivity",
        0x1A to "door",
        0x1B to "garage_door",
        0x1C to "gas",
        0x1D to "heat",
        0x1E to "light",
        0x1F to "lock",
        0x20 to "moisture",
        0x21 to "motion",
        0x22 to "moving",
        0x23 to "occupancy",
        0x24 to "plug",
        0x25 to "presence",
        0x26 to "problem",
        0x27 to "running",
        0x28 to "safety",
        0x29 to "smoke",
        0x2A to "sound",
        0x2B to "tamper",
        0x2C to "vibration",
        0x2D to "window",
    )

    private val BUTTON: Map<Int, String> = mapOf(
        0x01 to "press",
        0x02 to "double_press",
        0x03 to "triple_press",
        0x04 to "long_press",
        0x05 to "long_double_press",
        0x06 to "long_triple_press",
        0x80 to "hold_press",
        0x81 to "hold_release",
    )

    /**
     * 解码 BTHome v2 service data（UUID 之后的原始字节，首字节为 Device Information）。
     * 任何非法输入都返回 ok=false + 明确 reason，绝不抛异常。
     */
    fun parse(payload: ByteArray): BthomeResult {
        return try {
            parseHeader(payload)
        } catch (_: Throwable) {
            BthomeResult(ok = false, reason = "invalid_length", bytesLeft = 0)
        }
    }

    private fun parseHeader(payload: ByteArray): BthomeResult {
        if (payload.isEmpty()) {
            return BthomeResult(ok = false, reason = "empty", bytesLeft = 0)
        }
        val info = payload[0].toInt() and 0xFF
        val encrypted = (info and 0x01) != 0
        val triggerBased = (info and 0x04) != 0
        val version = (info ushr 5) and 0x07
        if (version != 2) {
            return BthomeResult(
                ok = false,
                reason = "version_not_2",
                version = version,
                encrypted = encrypted,
                triggerBased = triggerBased,
                bytesLeft = payload.size - 1,
            )
        }
        if (encrypted) {
            // 无预共享密钥，不做解密尝试；只上报 encrypted=true。
            return BthomeResult(
                ok = false,
                reason = "encrypted",
                version = version,
                encrypted = true,
                triggerBased = triggerBased,
                bytesLeft = payload.size - 1,
            )
        }
        return Parser(payload, version, triggerBased).run()
    }

    /** 解析状态机：每个对象类型一个独立小方法，避免单个超大方法拖慢编译器。 */
    private class Parser(
        private val payload: ByteArray,
        private val version: Int,
        private val triggerBased: Boolean,
    ) {
        private val readings = ArrayList<BthomeReading>()
        private val nameCounts = HashMap<String, Int>()
        private var packetId: Int? = null
        private var deviceTypeId: Int? = null
        private var firmware: String? = null
        private var i = 1

        fun run(): BthomeResult {
            while (i < payload.size) {
                val idStart = i
                val id = payload[i].toInt() and 0xFF
                i++
                val stopped = parseObject(id, idStart)
                if (stopped != null) return stopped
            }
            if (i == 1) {
                // 规格数据结构要求 Device Information 之后至少有一个对象；只有设备信息字节的包不给「成功无数据」
                return stop("truncated", 1, truncated = true)
            }
            return BthomeResult(
                ok = true,
                reason = null,
                version = version,
                encrypted = false,
                triggerBased = triggerBased,
                packetId = packetId,
                measurements = readings.toList(),
                deviceTypeId = deviceTypeId,
                firmware = firmware,
                unsupportedId = null,
                truncated = false,
                invalidValueId = null,
                bytesLeft = 0,
            )
        }

        private fun parseObject(id: Int, idStart: Int): BthomeResult? {
            if (id == 0x00) return parsePacketId(idStart)
            val spec = NUMERIC[id]
            if (spec != null) return parseNumeric(spec, idStart)
            val binaryName = BINARY[id]
            if (binaryName != null) return parseBinary(binaryName, id, idStart)
            return when (id) {
                0x64 -> parseLightLevel(idStart)
                0x3A -> parseButton(idStart)
                0x3B -> parseCommand(idStart)
                0x3C -> parseDimmer(idStart)
                0x53 -> parseText(idStart)
                0x54 -> parseRaw(idStart)
                0x50 -> parseTimestamp(idStart)
                0xF0 -> parseDeviceTypeId(idStart)
                0xF1 -> parseFirmware32(idStart)
                0xF2 -> parseFirmware24(idStart)
                else -> stop("unsupported_object", idStart, unsupportedId = id)
            }
        }

        private fun readUnsigned(off: Int, size: Int): Long {
            var v = 0L
            for (k in 0 until size) {
                v = v or ((payload[off + k].toLong() and 0xFF) shl (8 * k))
            }
            return v
        }

        private fun readSigned(off: Int, size: Int): Long {
            val u = readUnsigned(off, size)
            val shift = 64 - 8 * size
            return (u shl shift) shr shift
        }

        /** 只为同名序号占位（规格 0x00 None 事件仍占该按钮的位置，如 3A00 3A01 是第二个按钮的事件）。 */
        private fun reserveName(baseName: String) {
            nameCounts[baseName] = (nameCounts[baseName] ?: 0) + 1
        }

        private fun emit(id: Int, baseName: String, value: Any, unit: String?) {
            val n = (nameCounts[baseName] ?: 0) + 1
            nameCounts[baseName] = n
            val name = if (n == 1) baseName else "${baseName}_$n"
            readings.add(
                BthomeReading(
                    objectId = String.format(Locale.ROOT, "0x%02x", id),
                    name = name,
                    value = value,
                    unit = unit,
                    group = baseName,
                )
            )
        }

        private fun stop(
            reason: String,
            idStart: Int,
            unsupportedId: Int? = null,
            truncated: Boolean = false,
            invalidValueId: Int? = null,
        ): BthomeResult = BthomeResult(
            ok = false,
            reason = reason,
            version = version,
            encrypted = false,
            triggerBased = triggerBased,
            packetId = packetId,
            measurements = readings.toList(),
            deviceTypeId = deviceTypeId,
            firmware = firmware,
            unsupportedId = unsupportedId,
            truncated = truncated,
            invalidValueId = invalidValueId,
            bytesLeft = payload.size - idStart,
        )

        // 0x00 packet id：uint8，不是测量值
        private fun parsePacketId(idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            packetId = payload[i].toInt() and 0xFF
            i += 1
            return null
        }

        private fun parseNumeric(spec: NumSpec, idStart: Int): BthomeResult? {
            if (i + spec.size > payload.size) return stop("truncated", idStart, truncated = true)
            val raw = if (spec.signed) {
                readSigned(i, spec.size)
            } else {
                readUnsigned(i, spec.size)
            }
            i += spec.size
            val value = BigDecimal(raw.toString()).multiply(BigDecimal(spec.factor))
            emit(spec.id, spec.name, value, spec.unit)
            return null
        }

        // 二进制传感器：uint8，只允许 0/1
        private fun parseBinary(binaryName: String, id: Int, idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val v = payload[i].toInt() and 0xFF
            i += 1
            if (v != 0 && v != 1) {
                // 规格：二进制传感器值只允许 0/1，其它值不猜测为 false/true
                return stop("invalid_boolean", idStart, invalidValueId = id)
            }
            emit(id, binaryName, v == 1, null)
            return null
        }

        // 0x64 light level：枚举 0 dark / 1 twilight / 2 bright，越界按非法值停止解析
        private fun parseLightLevel(idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val v = payload[i].toInt() and 0xFF
            i += 1
            val label = when (v) {
                0 -> "dark"
                1 -> "twilight"
                2 -> "bright"
                else -> return stop("invalid_value", idStart, invalidValueId = 0x64)
            }
            emit(0x64, "light_level", label, null)
            return null
        }

        // 0x3A button：1 字节 event id
        private fun parseButton(idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val ev = payload[i].toInt() and 0xFF
            i += 1
            if (ev == 0x00) {
                // 规格 Events 表 0x3A 0x00 = None：不产生事件，但占用同名序号
                // （规格原文 3A00 3A01：第一个按钮无事件，第二个按钮 press → event_button_2）
                reserveName("event_button")
                return null
            }
            val label = BUTTON[ev] ?: return stop("invalid_value", idStart, invalidValueId = 0x3A)
            emit(0x3A, "event_button", label, null)
            return null
        }

        // 0x3B command：变长，第 2 字节高 3 位保留须为 0、低 5 位为参数字节数，第 3 字节 opcode
        private fun parseCommand(idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val lenByte = payload[i].toInt() and 0xFF
            i += 1
            if ((lenByte and 0xE0) != 0) return stop("invalid_length", idStart)
            val argLen = lenByte and 0x1F
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val opcode = payload[i].toInt() and 0xFF
            i += 1
            if (i + argLen > payload.size) return stop("truncated", idStart, truncated = true)
            val argsStart = i
            i += argLen
            val label = when (opcode) {
                0x00 -> "off"
                0x01 -> "on"
                0x02 -> "toggle"
                0x03 -> if (argLen >= 1) {
                    "step up ${payload[argsStart].toInt() and 0xFF} steps"
                } else {
                    "step up"
                }
                0x04 -> if (argLen >= 1) {
                    "step down ${payload[argsStart].toInt() and 0xFF} steps"
                } else {
                    "step down"
                }
                else -> return stop("unsupported_object", idStart, unsupportedId = 0x3B)
            }
            emit(0x3B, "event_command", label, null)
            return null
        }

        // 0x3C dimmer：2 字节（event id + steps）
        private fun parseDimmer(idStart: Int): BthomeResult? {
            if (i + 2 > payload.size) return stop("truncated", idStart, truncated = true)
            val ev = payload[i].toInt() and 0xFF
            val steps = payload[i + 1].toInt() and 0xFF
            i += 2
            if (ev == 0x00) {
                // 规格 Events 表 0x3C 0x00 = None：不产生事件，但占用同名序号（同 0x3A 规则）
                reserveName("event_dimmer")
                return null
            }
            val label = when (ev) {
                0x01 -> "rotate left $steps steps"
                0x02 -> "rotate right $steps steps"
                else -> return stop("invalid_value", idStart, invalidValueId = 0x3C)
            }
            emit(0x3C, "event_dimmer", label, null)
            return null
        }

        // 0x53 text：1 字节长度 + UTF-8 内容
        private fun parseText(idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val len = payload[i].toInt() and 0xFF
            i += 1
            if (i + len > payload.size) return stop("invalid_length", idStart)
            // 规格要求 text 为 UTF-8：严格解码，非法字节序列不静默替换成 U+FFFD
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val text = try {
                decoder.decode(ByteBuffer.wrap(payload, i, len)).toString()
            } catch (_: CharacterCodingException) {
                return stop("invalid_value", idStart, invalidValueId = 0x53)
            }
            i += len
            emit(0x53, "text", text, null)
            return null
        }

        // 0x54 raw：1 字节长度 + 原始字节（hex 字符串输出）
        private fun parseRaw(idStart: Int): BthomeResult? {
            if (i + 1 > payload.size) return stop("truncated", idStart, truncated = true)
            val len = payload[i].toInt() and 0xFF
            i += 1
            if (i + len > payload.size) return stop("invalid_length", idStart)
            val raw = hex(payload, i, len)
            i += len
            emit(0x54, "raw", raw, null)
            return null
        }

        // 0x50 timestamp：uint32 epoch 秒，返回 UTC datetime 字符串
        private fun parseTimestamp(idStart: Int): BthomeResult? {
            if (i + 4 > payload.size) return stop("truncated", idStart, truncated = true)
            val secs = readUnsigned(i, 4)
            i += 4
            emit(0x50, "timestamp", Instant.ofEpochSecond(secs).toString(), null)
            return null
        }

        // 0xF0 device type id：uint16
        private fun parseDeviceTypeId(idStart: Int): BthomeResult? {
            if (i + 2 > payload.size) return stop("truncated", idStart, truncated = true)
            deviceTypeId = readUnsigned(i, 2).toInt()
            i += 2
            return null
        }

        // 0xF1 firmware version：uint32，规格示例 F100010204 → 4.2.1.0（字节逆序点分）
        private fun parseFirmware32(idStart: Int): BthomeResult? {
            if (i + 4 > payload.size) return stop("truncated", idStart, truncated = true)
            firmware = (3 downTo 0).joinToString(".") {
                (payload[i + it].toInt() and 0xFF).toString()
            }
            i += 4
            return null
        }

        // 0xF2 firmware version：uint24，规格示例 F2000106 → 6.1.0（字节逆序点分）
        private fun parseFirmware24(idStart: Int): BthomeResult? {
            if (i + 3 > payload.size) return stop("truncated", idStart, truncated = true)
            firmware = (2 downTo 0).joinToString(".") {
                (payload[i + it].toInt() and 0xFF).toString()
            }
            i += 3
            return null
        }
    }

    private fun hex(p: ByteArray, off: Int, len: Int): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(len * 2)
        for (k in 0 until len) {
            val v = p[off + k].toInt() and 0xFF
            sb.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return sb.toString()
    }
}

/**
 * R160：同一扫描窗口内的 BTHome 环境传感器归并器（纯 JVM，线程安全）。
 * 归并键：大写去空白 MAC，空 MAC 回落 "unknown"。
 *
 * 所有状态由同一把锁保护：accept 原子完成归并与去重，finish 在同一把锁内关闭接收并生成快照，
 * 关闭后迟到的 accept/noteHandlerError 一律忽略。时间字段由调用方传入「扫描开始后相对毫秒」，
 * 本类原样保存，不二次归零。
 */
class BtEnvSession {
    private class Entry(
        val key: String,
        var mac: String,
        var name: String?,
        var bestRssi: Int,
        var minRssi: Int,
        var lastRssi: Int,
        var sightings: Int,
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        var encrypted: Boolean,
        var triggerBased: Boolean,
        var packetId: Int?,
        val measurements: LinkedHashMap<String, BthomeReading>,
        var parseErrors: Int,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val seenMacs = LinkedHashSet<String>()
    private var duplicates = 0
    private var handlerErrors = 0
    private var closed = false

    private fun cleanMac(mac: String?): String? = mac?.trim()?.takeIf { it.isNotEmpty() }

    private fun cleanName(name: String?): String? = name?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 处理一条扫描结果：result 为 null 表示非 BTHome 0xFCD2 广播（仅计入 devicesSeen）；
     * 非 null 表示该设备是 BTHome 环境传感器（计入 envDeviceCount）。关闭后调用被忽略。
     */
    @Synchronized
    fun accept(mac: String?, name: String?, rssi: Int, ts: Long, result: BthomeResult?) {
        if (closed) return
        val m = cleanMac(mac)?.uppercase()
        if (m != null) seenMacs.add(m)
        if (result == null) return
        val key = m ?: "unknown"
        val cleanN = cleanName(name)
        val existing = entries[key]
        if (existing == null) {
            val map = LinkedHashMap<String, BthomeReading>()
            for (r in result.measurements) map[r.name] = r
            entries[key] = Entry(
                key = key,
                mac = key,
                name = cleanN,
                bestRssi = rssi,
                minRssi = rssi,
                lastRssi = rssi,
                sightings = 1,
                firstSeenMs = ts,
                lastSeenMs = ts,
                encrypted = result.encrypted,
                triggerBased = result.triggerBased,
                packetId = result.packetId,
                measurements = map,
                parseErrors = if (result.ok) 0 else 1,
            )
            return
        }
        existing.sightings += 1
        if (rssi > existing.bestRssi) existing.bestRssi = rssi
        if (rssi < existing.minRssi) existing.minRssi = rssi
        existing.lastRssi = rssi
        if (ts > existing.lastSeenMs) existing.lastSeenMs = ts
        if (cleanN != null) existing.name = cleanN
        existing.encrypted = result.encrypted
        existing.triggerBased = result.triggerBased
        if (!result.ok) existing.parseErrors += 1

        val pid = result.packetId
        if (pid != null && existing.packetId != null && pid == existing.packetId) {
            // 规格：packet id 与上次相同 → 跳过读数更新（重复广播）
            duplicates += 1
            return
        }
        if (pid != null) existing.packetId = pid
        // 同名分组按「最新一帧」整体替换：新帧只带 temperature 时，旧帧的 temperature_2 不得残留
        val newGroups = HashSet<String>()
        for (r in result.measurements) newGroups.add(r.group.ifEmpty { r.name })
        if (newGroups.isNotEmpty()) {
            val iter = existing.measurements.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                val g = e.value.group.ifEmpty { e.value.name }
                if (g in newGroups) iter.remove()
            }
        }
        for (r in result.measurements) {
            existing.measurements[r.name] = r
        }
    }

    /** 单条广播解析/处理抛异常时累计（报告里 handlerErrors 仅在 >0 时出现）。 */
    @Synchronized
    fun noteHandlerError() {
        if (!closed) handlerErrors += 1
    }

    /**
     * 结束接收并在同一把锁内生成快照；关闭后 accept/noteHandlerError 均被忽略。
     * scannedMs 在锁内对已记录的 lastSeenMs 取大，保证并发回调下 lastSeenMs ≤ scannedMs 恒成立。
     */
    @Synchronized
    fun finish(scannedMs: Int): String {
        closed = true
        val list = entries.values.sortedWith(
            compareByDescending<Entry> { it.bestRssi }
                .thenByDescending { it.sightings }
                .thenBy { it.mac }
        )
        val envDeviceCount = list.size
        val devicesSeen = seenMacs.size
        val maxSeenMs = list.maxOfOrNull { it.lastSeenMs } ?: 0L
        val effectiveScannedMs = maxOf(scannedMs.toLong(), maxSeenMs)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        return buildJsonObject {
            put("scannedMs", effectiveScannedMs)
            put("devicesSeen", devicesSeen)
            put("envDeviceCount", envDeviceCount)
            put("duplicates", duplicates)
            put("devices", buildJsonArray {
                for (e in list) {
                    add(buildJsonObject {
                        put("mac", e.mac)
                        put("name", e.name?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("bestRssi", e.bestRssi)
                        put("lastRssi", e.lastRssi)
                        put("minRssi", e.minRssi)
                        put("sightings", e.sightings)
                        put("firstSeenMs", e.firstSeenMs)
                        put("lastSeenMs", e.lastSeenMs)
                        put("encrypted", e.encrypted)
                        put("triggerBased", e.triggerBased)
                        put("packetId", e.packetId?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("measurements", buildJsonArray {
                            for (r in e.measurements.values) {
                                add(buildJsonObject {
                                    put("name", r.name)
                                    put("value", valueJson(r.value))
                                    put("unit", r.unit?.let { JsonPrimitive(it) } ?: JsonNull)
                                })
                            }
                        })
                        put("parseErrors", e.parseErrors)
                    })
                }
            })
            put("limits", JsonArray(BtEnvText.LIMITS.map { JsonPrimitive(it) }))
            if (handlerErrors > 0) put("handlerErrors", handlerErrors)
            if (envDeviceCount == 0) put("guide", BtEnvText.GUIDE)
        }.toString()
    }

    private fun valueJson(v: Any): JsonElement = when (v) {
        is BigDecimal -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }
}

/** R160：面向用户的边界说明与空结果指引。 */
object BtEnvText {
    val LIMITS: List<String> = listOf(
        "只解码 BTHome v2 明文广播（服务数据 0xFCD2）：加密广播（Device Information bit0=1）无预共享密钥，无法解密，只上报 encrypted=true。",
        "BTHome v1 与小米 MiBeacon（0xFE95，需绑定密钥）/青屏（0xFDCD）等私有格式未纳入识别；只处理本次扫描窗口内 0xFCD2 服务数据。",
        "未知 object id 按规格停止解析后续对象，因此设备新固件追加字段会导致该字段之后的读数看不到；同名多值只保留最新一帧。",
        "RSSI 受遮挡、手机壳与握持影响，只表示相对远近，不能用于精确定位。",
        "只读扫描，不连接设备、不配对、不写任何 GATT 特征；读数仅反映广播内容，未经校准的廉价传感器可能存在偏差。",
    )

    const val GUIDE =
        "未发现 BTHome v2 环境传感器：确认蓝牙已开启且定位开关打开、靠近设备并用更长的 duration_ms 再扫一次；确认设备固件使用 BTHome v2（服务数据 UUID 0xFCD2），BTHome v1 或小米 MiBeacon 等私有格式不在本工具支持范围内。"
}
