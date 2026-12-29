package com.dc.andagent.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * R162：RDTech UM24C/UM25C/UM34C USB 功率计数据帧编解码（纯 JVM，不依赖 Android，不抛异常）。
 * 协议出处：sigrok wiki「RDTech UM series」页面。
 * 主机发送 1 字节命令 0xF0，设备返回 130 字节大端无符号数据帧；UM34C 末字节为 XOR 校验和，
 * UM24C/UM25C 末字节无校验。三型号帧布局一致，仅电压/电流分辨率不同。
 */
data class UmGroup(val mah: Long, val mwh: Long)

data class UmReading(
    val model: String,
    val modelId: Int,
    val voltage: BigDecimal,
    val current: BigDecimal,
    val power: BigDecimal,
    val powerMw: Long,
    val temperatureC: Int,
    val temperatureF: Int,
    val dataLinePlus: BigDecimal,
    val dataLineMinus: BigDecimal,
    val chargingModeId: Int,
    val chargingMode: String?,
    val selectedGroup: Int,
    val groups: List<UmGroup>,
    val recordMah: Long,
    val recordMwh: Long,
    val recordThreshold: BigDecimal,
    val recordSeconds: Long,
    val recordingActive: Boolean,
    val screenTimeoutMin: Int,
    val brightness: Int,
    val resistance: BigDecimal,
    val screen: Int,
    val checksumVerified: Boolean,
)

object UmMeterCodec {
    const val PACKET_SIZE = 130
    val READ_COMMAND: ByteArray = byteArrayOf(0xF0.toByte())
    val MODEL_IDS: Map<Int, String> = mapOf(0x0963 to "UM24C", 0x09C9 to "UM25C", 0x0D4C to "UM34C")
    val CHECKSUM_POSITIONS: IntArray = intArrayOf(
        1, 3, 7, 9, 15, 17, 19, 23, 31, 39, 41, 45, 49, 53, 55, 57, 59, 63, 67, 69,
        73, 79, 83, 89, 97, 99, 109, 111, 113, 119, 121, 127,
    )
    val CHARGING_MODES: Map<Int, String> = mapOf(
        0 to "UNKNOWN",
        1 to "QC2.0",
        2 to "QC3.0",
        3 to "APP2.4A",
        4 to "APP2.1A",
        5 to "APP1.0A",
        6 to "APP0.5A",
        7 to "DCP1.5A",
        8 to "SAMSUNG",
    )

    private fun u16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun u32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)

    /** 偏移处 2 字节大端是否为已知型号 ID；越界/未知返回 null。 */
    fun modelAt(buf: ByteArray, offset: Int): Int? {
        // 用 offset >= buf.size - 1 而非 offset + 1 >= buf.size，避免 offset=Int.MAX_VALUE 时加法溢出。
        if (offset < 0 || offset >= buf.size - 1) return null
        val id = u16(buf, offset)
        return if (MODEL_IDS.containsKey(id)) id else null
    }

    /** 帧校验和（XOR 指定位置）；size < PACKET_SIZE 返回 null。 */
    fun checksum(frame: ByteArray): Int? {
        if (frame.size < PACKET_SIZE) return null
        var acc = 0
        for (pos in CHECKSUM_POSITIONS) {
            acc = acc xor (frame[pos].toInt() and 0xFF)
        }
        return acc
    }

    sealed class ParseResult {
        data class Ok(val reading: UmReading) : ParseResult()
        /** reason ∈ {"bad_length","unknown_model","checksum_mismatch"}。 */
        data class Invalid(
            val reason: String,
            val modelId: Int? = null,
            val expectedChecksum: Int? = null,
            val actualChecksum: Int? = null,
        ) : ParseResult()
    }

    fun parse(frame: ByteArray): ParseResult {
        if (frame.size != PACKET_SIZE) return ParseResult.Invalid("bad_length")
        val modelId = u16(frame, 0)
        val model = MODEL_IDS[modelId] ?: return ParseResult.Invalid("unknown_model", modelId = modelId)
        val isUm34c = modelId == 0x0D4C
        if (isUm34c) {
            val expected = checksum(frame)!!
            val actual = frame[129].toInt() and 0xFF
            if (expected != actual) {
                return ParseResult.Invalid(
                    "checksum_mismatch",
                    modelId = modelId,
                    expectedChecksum = expected,
                    actualChecksum = actual,
                )
            }
        }
        val isUm25c = modelId == 0x09C9
        val voltageRaw = u16(frame, 2)
        val currentRaw = u16(frame, 4)
        val powerMw = u32(frame, 6)
        val groups = (0 until 10).map { i ->
            val base = 16 + i * 8
            UmGroup(mah = u32(frame, base), mwh = u32(frame, base + 4))
        }
        val chargingModeId = u16(frame, 100)
        val reading = UmReading(
            model = model,
            modelId = modelId,
            voltage = BigDecimal.valueOf(voltageRaw.toLong(), if (isUm25c) 3 else 2),
            current = BigDecimal.valueOf(currentRaw.toLong(), if (isUm25c) 4 else 3),
            power = BigDecimal.valueOf(powerMw, 3),
            powerMw = powerMw,
            temperatureC = u16(frame, 10),
            temperatureF = u16(frame, 12),
            dataLinePlus = BigDecimal.valueOf(u16(frame, 96).toLong(), 2),
            dataLineMinus = BigDecimal.valueOf(u16(frame, 98).toLong(), 2),
            chargingModeId = chargingModeId,
            chargingMode = CHARGING_MODES[chargingModeId],
            selectedGroup = u16(frame, 14),
            groups = groups,
            recordMah = u32(frame, 102),
            recordMwh = u32(frame, 106),
            recordThreshold = BigDecimal.valueOf(u16(frame, 110).toLong(), 2),
            recordSeconds = u32(frame, 112),
            recordingActive = u16(frame, 116) == 1,
            screenTimeoutMin = u16(frame, 118),
            brightness = u16(frame, 120),
            resistance = BigDecimal.valueOf(u32(frame, 122), 1),
            screen = u16(frame, 126),
            checksumVerified = isUm34c,
        )
        return ParseResult.Ok(reading)
    }

    fun readingJson(r: UmReading): JsonObject = buildJsonObject {
        put("model", r.model)
        put("modelId", "0x%04x".format(Locale.ROOT, r.modelId))
        put("voltage", JsonPrimitive(r.voltage))
        put("current", JsonPrimitive(r.current))
        put("power", JsonPrimitive(r.power))
        put("powerMw", JsonPrimitive(r.powerMw))
        put("temperatureC", JsonPrimitive(r.temperatureC))
        put("temperatureF", JsonPrimitive(r.temperatureF))
        put("dataLinePlus", JsonPrimitive(r.dataLinePlus))
        put("dataLineMinus", JsonPrimitive(r.dataLineMinus))
        put("chargingMode", r.chargingMode?.let { JsonPrimitive(it) } ?: JsonNull)
        put("chargingModeId", JsonPrimitive(r.chargingModeId))
        put("selectedGroup", JsonPrimitive(r.selectedGroup))
        putJsonArray("groups") {
            r.groups.forEach { g ->
                add(buildJsonObject {
                    put("mah", JsonPrimitive(g.mah))
                    put("mwh", JsonPrimitive(g.mwh))
                })
            }
        }
        put("record", buildJsonObject {
            put("mah", JsonPrimitive(r.recordMah))
            put("mwh", JsonPrimitive(r.recordMwh))
            put("threshold", JsonPrimitive(r.recordThreshold))
            put("seconds", JsonPrimitive(r.recordSeconds))
            put("active", JsonPrimitive(r.recordingActive))
        })
        put("settings", buildJsonObject {
            put("screenTimeoutMin", JsonPrimitive(r.screenTimeoutMin))
            put("brightness", JsonPrimitive(r.brightness))
            put("screen", JsonPrimitive(r.screen))
        })
        put("resistance", JsonPrimitive(r.resistance))
        put("checksumVerified", JsonPrimitive(r.checksumVerified))
    }
}

/**
 * 字节流分帧器：从连续 SPP 字节流中找出已知型号 ID 起始的 130 字节帧。
 * 缓冲上限受控，不抛异常，每个循环必消费至少 1 字节。
 */
class UmFramer {
    private var buf: ByteArray = ByteArray(0)
    private var dropped: Long = 0L

    fun feed(chunk: ByteArray): List<UmMeterCodec.ParseResult> {
        val out = mutableListOf<UmMeterCodec.ParseResult>()
        if (chunk.isNotEmpty()) {
            val merged = ByteArray(buf.size + chunk.size)
            System.arraycopy(buf, 0, merged, 0, buf.size)
            System.arraycopy(chunk, 0, merged, buf.size, chunk.size)
            buf = merged
        }
        while (buf.size >= UmMeterCodec.PACKET_SIZE) {
            var start = -1
            for (i in 0..buf.size - 2) {
                if (UmMeterCodec.modelAt(buf, i) != null) {
                    start = i
                    break
                }
            }
            if (start < 0) {
                val keep = minOf(1, buf.size)
                val drop = buf.size - keep
                if (drop > 0) {
                    dropped += drop
                    buf = buf.copyOfRange(buf.size - keep, buf.size)
                }
                break
            }
            if (start + UmMeterCodec.PACKET_SIZE > buf.size) {
                if (start > 0) {
                    dropped += start
                    buf = buf.copyOfRange(start, buf.size)
                }
                break
            }
            if (start > 0) {
                dropped += start
                buf = buf.copyOfRange(start, buf.size)
            }
            val frame = buf.copyOfRange(0, UmMeterCodec.PACKET_SIZE)
            val result = UmMeterCodec.parse(frame)
            out.add(result)
            if (result is UmMeterCodec.ParseResult.Ok) {
                buf = buf.copyOfRange(UmMeterCodec.PACKET_SIZE, buf.size)
            } else {
                // 校验和/解析失败：只丢弃 1 字节后重新寻找型号起始，避免死循环。
                buf = buf.copyOfRange(1, buf.size)
            }
        }
        if (buf.size > 520) {
            val keep = 129
            val drop = buf.size - keep
            dropped += drop
            buf = buf.copyOfRange(buf.size - keep, buf.size)
        }
        return out
    }

    fun pendingBytes(): Int = buf.size

    fun droppedNoiseBytes(): Long = dropped

    fun reset() {
        buf = ByteArray(0)
        dropped = 0L
    }
}

object UmMeterStats {
    data class Metric(val min: BigDecimal, val max: BigDecimal, val avg: BigDecimal, val latest: BigDecimal)
    data class Stats(
        val voltage: Metric,
        val current: Metric,
        val power: Metric,
        val temperatureC: Metric,
        val sampleSpanMs: Long,
        val sampledEnergyMwh: BigDecimal?,
    )

    private fun metric(values: List<BigDecimal>): Metric {
        var min = values[0]
        var max = values[0]
        var sum = BigDecimal.ZERO
        for (v in values) {
            if (v < min) min = v
            if (v > max) max = v
            sum = sum.add(v)
        }
        val avg = sum.divide(BigDecimal.valueOf(values.size.toLong()), 3, RoundingMode.HALF_UP)
        return Metric(min = min, max = max, avg = avg, latest = values.last())
    }

    fun compute(samples: List<Pair<Long, UmReading>>): Stats? {
        if (samples.isEmpty()) return null
        val voltages = samples.map { it.second.voltage }
        val currents = samples.map { it.second.current }
        val powers = samples.map { it.second.power }
        val temps = samples.map { BigDecimal.valueOf(it.second.temperatureC.toLong()) }
        val span = if (samples.size < 2) 0L else samples.last().first - samples.first().first
        val energy: BigDecimal? = if (samples.size < 2 || span <= 0L) {
            null
        } else {
            // 采样积分估算，非设备计量：梯形积分 Σ (p[i]+p[i+1])/2 * Δt_ms / 3_600_000 * 1000（mWh）。
            var acc = BigDecimal.ZERO
            for (i in 0 until samples.size - 1) {
                val dt = BigDecimal.valueOf(samples[i + 1].first - samples[i].first)
                if (dt <= BigDecimal.ZERO) continue
                acc = acc.add((samples[i].second.power.add(samples[i + 1].second.power)).multiply(dt))
            }
            acc.multiply(BigDecimal.valueOf(1000L))
                .divide(BigDecimal.valueOf(7_200_000L), 10, RoundingMode.HALF_UP)
                .setScale(4, RoundingMode.HALF_UP)
        }
        return Stats(
            voltage = metric(voltages),
            current = metric(currents),
            power = metric(powers),
            temperatureC = metric(temps),
            sampleSpanMs = span,
            sampledEnergyMwh = energy,
        )
    }

    private fun metricJson(m: Metric): JsonObject = buildJsonObject {
        put("min", JsonPrimitive(m.min))
        put("max", JsonPrimitive(m.max))
        put("avg", JsonPrimitive(m.avg))
        put("latest", JsonPrimitive(m.latest))
    }

    fun statsJson(s: Stats): JsonObject = buildJsonObject {
        put("voltage", metricJson(s.voltage))
        put("current", metricJson(s.current))
        put("power", metricJson(s.power))
        put("temperatureC", metricJson(s.temperatureC))
        put("sampleSpanMs", JsonPrimitive(s.sampleSpanMs))
        put("sampledEnergyMwh", s.sampledEnergyMwh?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}

object UmMeterText {
    val LIMITS: List<String> = listOf(
        "仅支持 RDTech UM24C/UM25C/UM34C（按帧头型号 0x0963/0x09c9/0x0d4c 识别），其它型号（如 TC66C）不解析",
        "连接方式为经典蓝牙 SPP（RFCOMM），需先在系统蓝牙设置与设备配对（HC-05 类模块配对码 1234）；不支持 BLE 连接",
        "只发送 0xF0 读取数据命令，不切换屏幕、不清空数据组、不改阈值/背光/超时设置",
        "只返回设备上报的瞬时读数；sampledEnergyMwh 为按采样梯形积分估算值，精度取决于设备精度与采样间隔，非设备计量值",
        "UM34C 校验和不匹配的帧被丢弃并计入 checksumErrors；UM24C/UM25C 末字节无校验，不校验",
        "需要蓝牙权限（Android 12+ BLUETOOTH_CONNECT）；不落盘、不缓存历史",
        "采样窗口内设备无应答计入 timeouts；连接需设备已配对且未被其它主机占用",
    )

    const val GUIDE_NO_DATA =
        "未收到数据帧：确认功率计已开机、机身蓝牙开关已打开、已在系统蓝牙设置配对（HC-05 类模块配对码 1234），且未被其它 App/主机占用连接；可增大 duration_ms 重试。"

    const val GUIDE_NO_DEVICE =
        "未找到已配对的 UM 功率计：请先在系统蓝牙设置中与 UM24C/UM25C/UM34C（或 HC-05 类 SPP 模块）配对后再重试。"

    const val GUIDE_NOT_BONDED =
        "请在系统蓝牙设置配对（配对码 1234）后重试"

    const val GUIDE_MULTIPLE =
        "找到多台 UM 功率计候选，请用 mac 指定目标设备"
}
