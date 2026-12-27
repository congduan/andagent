package com.dc.andagent.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * R157：BLE 标准健康档案原始字节解析（纯 JVM，不依赖 Android）。
 * 覆盖 Weight Scale 0x181D/0x2A9D、Blood Pressure 0x1810/0x2A35、
 * Body Composition 0x181B/0x2A9C。字节按小端读取（血压/脉率为 IEEE-11073 SFLOAT）；
 * 任何越界/长度不足返回 null。
 */
object BleHealthCodec {
    const val WEIGHT_SERVICE = "181d"
    const val WEIGHT_MEASUREMENT = "2a9d"
    const val BP_SERVICE = "1810"
    const val BP_MEASUREMENT = "2a35"
    const val BODY_SERVICE = "181b"
    const val BODY_MEASUREMENT = "2a9c"

    private const val LB_TO_KG = 0.45359237
    private const val KPA_TO_MMHG = 7.50062
    private const val INCH_TO_M = 0.0254

    fun serviceKeyForUuid(raw: String?): String? {
        return try {
            val expanded = BleUuids.expand(raw) ?: return null
            when (BleUuids.short(expanded)) {
                WEIGHT_SERVICE -> "weight"
                BP_SERVICE -> "blood_pressure"
                BODY_SERVICE -> "body_composition"
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun measurementUuid(kind: String): String? = when (kind) {
        "weight" -> BleUuids.expand(WEIGHT_MEASUREMENT)
        "blood_pressure" -> BleUuids.expand(BP_MEASUREMENT)
        "body_composition" -> BleUuids.expand(BODY_MEASUREMENT)
        else -> null
    }

    fun formatTimestamp(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
    ): String? {
        if (year !in 1582..9999) return null
        if (month !in 1..12) return null
        if (day !in 1..daysInMonth(year, month)) return null
        if (hour !in 0..23) return null
        if (minute !in 0..59) return null
        if (second !in 0..59) return null
        return String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d", year, month, day, hour, minute, second)
    }

    private fun isLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 0
    }

    fun parse(kind: String, bytes: ByteArray): JsonObject? {
        return try {
            when (kind) {
                "weight" -> parseWeight(bytes)
                "blood_pressure" -> parseBloodPressure(bytes)
                "body_composition" -> parseBodyComposition(bytes)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /* ------------------------------ internals ------------------------------ */

    private class ByteReader(private val bytes: ByteArray) {
        private var pos = 0

        fun u8(): Int? {
            if (pos + 1 > bytes.size) return null
            val v = bytes[pos].toInt() and 0xFF
            pos += 1
            return v
        }

        fun u16(): Int? {
            if (pos + 2 > bytes.size) return null
            val lo = bytes[pos].toInt() and 0xFF
            val hi = bytes[pos + 1].toInt() and 0xFF
            pos += 2
            return lo or (hi shl 8)
        }
    }

    /** null = 字节不足（截断）；formatted=null 表示字节齐全但时间值非法。 */
    private data class TimestampRead(val formatted: String?)

    private fun readTimestamp(r: ByteReader): TimestampRead? {
        val year = r.u16() ?: return null
        val month = r.u8() ?: return null
        val day = r.u8() ?: return null
        val hour = r.u8() ?: return null
        val minute = r.u8() ?: return null
        val second = r.u8() ?: return null
        return TimestampRead(formatTimestamp(year, month, day, hour, minute, second))
    }

    private fun round(value: Double, factor: Double): Double = Math.round(value * factor) / factor

    private fun round1(value: Double): Double = round(value, 10.0)
    private fun round3(value: Double): Double = round(value, 1000.0)

    /**
     * IEEE-11073 16-bit SFLOAT（小端原始 u16）：12 位有符号尾数 + 4 位有符号指数。
     * 特殊值（NaN/±∞/NRes/Reserved）返回 null，表示测量失败/不可用。
     */
    private fun decodeSfloat(raw: Int): Double? {
        when (raw) {
            0x07FE, 0x07FF, 0x0800, 0x0801, 0x0802 -> return null
        }
        var mantissa = raw and 0x0FFF
        if (mantissa >= 0x0800) mantissa -= 0x1000
        var exponent = (raw shr 12) and 0x0F
        if (exponent >= 8) exponent -= 16
        return java.math.BigDecimal.valueOf(mantissa.toLong(), -exponent).toDouble()
    }

    private fun parseWeight(bytes: ByteArray): JsonObject? {
        val r = ByteReader(bytes)
        val flags = r.u8() ?: return null
        val imperial = flags and 0x01 != 0
        val rawWeight = r.u16() ?: return null
        if (rawWeight == 0xFFFF) return null

        val unit = if (imperial) "lb" else "kg"
        val weight = if (imperial) round3(rawWeight * 0.01) else round3(rawWeight * 0.005)
        val weightKg = if (imperial) {
            round3(rawWeight * 0.01 * LB_TO_KG)
        } else {
            round3(rawWeight * 0.005)
        }

        var timestamp: String? = null
        if (flags and 0x02 != 0) {
            val ts = readTimestamp(r) ?: return null
            timestamp = ts.formatted
        }
        var userId: Int? = null
        if (flags and 0x04 != 0) {
            userId = r.u8() ?: return null
        }
        var bmi: Double? = null
        var heightM: Double? = null
        if (flags and 0x08 != 0) {
            val rawBmi = r.u16() ?: return null
            val rawHeight = r.u16() ?: return null
            if (rawBmi != 0xFFFF) {
                bmi = round1(rawBmi * 0.1)
            }
            if (rawHeight != 0xFFFF) {
                heightM = if (imperial) {
                    round3(rawHeight * 0.1 * INCH_TO_M)
                } else {
                    round3(rawHeight * 0.001)
                }
            }
        }

        return buildJsonObject {
            put("type", "weight")
            put("unit", unit)
            put("weight", weight)
            put("weightKg", weightKg)
            if (timestamp != null) put("timestamp", timestamp)
            if (userId != null) put("userId", userId)
            if (bmi != null) put("bmi", bmi)
            if (heightM != null) put("heightM", heightM)
        }
    }

    private fun parseBloodPressure(bytes: ByteArray): JsonObject? {
        val r = ByteReader(bytes)
        val flags = r.u8() ?: return null
        val kpa = flags and 0x01 != 0
        val rawSys = r.u16() ?: return null
        val rawDia = r.u16() ?: return null
        val rawMap = r.u16() ?: return null

        val unit = if (kpa) "kPa" else "mmHg"
        val systolicRaw = decodeSfloat(rawSys) ?: return null
        val diastolicRaw = decodeSfloat(rawDia) ?: return null
        val mapRaw = decodeSfloat(rawMap) ?: return null
        val systolic = systolicRaw
        val diastolic = diastolicRaw
        val map = mapRaw

        var timestamp: String? = null
        if (flags and 0x02 != 0) {
            val ts = readTimestamp(r) ?: return null
            timestamp = ts.formatted
        }
        var pulseRate: Double? = null
        if (flags and 0x04 != 0) {
            val rawPulse = r.u16() ?: return null
            val decodedPulse = decodeSfloat(rawPulse)
            if (decodedPulse != null) pulseRate = decodedPulse
        }
        var userId: Int? = null
        if (flags and 0x08 != 0) {
            userId = r.u8() ?: return null
        }
        var status: JsonObject? = null
        if (flags and 0x10 != 0) {
            val rawStatus = r.u16() ?: return null
            status = buildJsonObject {
                put("bodyMovement", rawStatus and 0x0001 != 0)
                put("cuffTooLoose", rawStatus and 0x0002 != 0)
                put("irregularPulse", rawStatus and 0x0004 != 0)
                put("pulseRateRange", when ((rawStatus shr 3) and 0x03) {
                    0 -> "within"
                    1 -> "aboveUpper"
                    2 -> "belowLower"
                    else -> "reserved"
                })
                put("improperMeasurementPosition", rawStatus and 0x0020 != 0)
            }
        }

        return buildJsonObject {
            put("type", "blood_pressure")
            put("unit", unit)
            put("systolic", systolic)
            put("diastolic", diastolic)
            put("map", map)
            val mmhgMultiplier = if (kpa) KPA_TO_MMHG else 1.0
            put("systolicMmHg", round1(systolicRaw * mmhgMultiplier))
            put("diastolicMmHg", round1(diastolicRaw * mmhgMultiplier))
            put("mapMmHg", round1(mapRaw * mmhgMultiplier))
            if (pulseRate != null) put("pulseRate", pulseRate)
            if (userId != null) put("userId", userId)
            if (timestamp != null) put("timestamp", timestamp)
            if (status != null) put("status", status)
        }
    }

    private fun parseBodyComposition(bytes: ByteArray): JsonObject? {
        val r = ByteReader(bytes)
        val flags = r.u16() ?: return null
        val imperial = flags and 0x0001 != 0
        val rawBodyFat = r.u16() ?: return null
        if (rawBodyFat == 0xFFFF) return null
        val bodyFatPercent = round1(rawBodyFat * 0.1)

        var timestamp: String? = null
        if (flags and 0x0002 != 0) {
            val ts = readTimestamp(r) ?: return null
            timestamp = ts.formatted
        }
        var userId: Int? = null
        if (flags and 0x0004 != 0) {
            userId = r.u8() ?: return null
        }
        var basalMetabolism: Int? = null
        if (flags and 0x0008 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) basalMetabolism = raw
        }
        var musclePercent: Double? = null
        if (flags and 0x0010 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) musclePercent = round1(raw * 0.1)
        }

        fun massFrom(raw: Int): Double =
            if (imperial) round3(raw * 0.01 * LB_TO_KG) else round3(raw * 0.005)

        var muscleMassKg: Double? = null
        if (flags and 0x0020 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) muscleMassKg = massFrom(raw)
        }
        var fatFreeMassKg: Double? = null
        if (flags and 0x0040 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) fatFreeMassKg = massFrom(raw)
        }
        var softLeanMassKg: Double? = null
        if (flags and 0x0080 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) softLeanMassKg = massFrom(raw)
        }
        var bodyWaterMassKg: Double? = null
        if (flags and 0x0100 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) bodyWaterMassKg = massFrom(raw)
        }
        var impedanceOhm: Double? = null
        if (flags and 0x0200 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) impedanceOhm = round1(raw * 0.1)
        }
        var weightKg: Double? = null
        if (flags and 0x0400 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) weightKg = massFrom(raw)
        }
        var heightM: Double? = null
        if (flags and 0x0800 != 0) {
            val raw = r.u16() ?: return null
            if (raw != 0xFFFF) {
                heightM = if (imperial) {
                    round3(raw * 0.1 * INCH_TO_M)
                } else {
                    round3(raw * 0.001)
                }
            }
        }
        val multiPacket = flags and 0x1000 != 0

        return buildJsonObject {
            put("type", "body_composition")
            put("sourceUnit", if (imperial) "imperial" else "si")
            put("bodyFatPercent", bodyFatPercent)
            if (timestamp != null) put("timestamp", timestamp)
            if (userId != null) put("userId", userId)
            if (basalMetabolism != null) put("basalMetabolismKj", basalMetabolism)
            if (musclePercent != null) put("musclePercent", musclePercent)
            if (muscleMassKg != null) put("muscleMassKg", muscleMassKg)
            if (fatFreeMassKg != null) put("fatFreeMassKg", fatFreeMassKg)
            if (softLeanMassKg != null) put("softLeanMassKg", softLeanMassKg)
            if (bodyWaterMassKg != null) put("bodyWaterMassKg", bodyWaterMassKg)
            if (impedanceOhm != null) put("impedanceOhm", impedanceOhm)
            if (weightKg != null) put("weightKg", weightKg)
            if (heightM != null) put("heightM", heightM)
            if (multiPacket) put("multiPacket", true)
        }
    }
}
