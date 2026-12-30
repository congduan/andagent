package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * USB TEMPer 系列温湿度计（HID 型号）协议规则（参数解析 + 固件前缀解算表 + 读数解析）。
 * 纯 JVM：不依赖 Android，不抛异常，坏输入返回 error 字符串或 null。
 */
data class UsbEnvArgs(
    val action: String,
    val deviceId: Int?,
    val vidPid: String?,
    val interfaceIndex: Int?,
    val timeoutMs: Int,
    val error: String?,
)

data class FirmwareProfile(
    val label: String,
    val internalTemperatureOffset: Int,
    val internalTemperatureDivisor: Double,
    val internalHumidityOffset: Int?,
    val internalHumidityDivisor: Double?,
    val externalTemperatureOffset: Int?,
    val externalTemperatureDivisor: Double?,
    val externalHumidityOffset: Int?,
    val externalHumidityDivisor: Double?,
    val sht20: Boolean,
)

data class SensorReading(
    val firmware: String,
    val profileLabel: String?,
    val recognized: Boolean,
    val internalTemperatureC: Double?,
    val internalHumidityPct: Double?,
    val externalTemperatureC: Double?,
    val externalHumidityPct: Double?,
)

object UsbTempSensorRules {
    const val ACTION_LIST = "list"
    const val ACTION_READ = "read"
    const val FAMILY_HID = "temper_hid"
    const val FAMILY_SERIAL = "temper_serial"
    const val DEFAULT_TIMEOUT_MS = 2000
    val TIMEOUT_MS_RANGE = 200..10000
    const val REPORT_ID = 0x01
    const val SET_REPORT_VALUE = 0x0201
    const val IDLE_MS = 200
    const val MAX_FIRMWARE_ATTEMPTS = 10
    const val MAX_FIRMWARE_CHARS = 64
    const val NO_SENSOR_HI = 0x4E
    const val NO_SENSOR_LO = 0x20

    val FIRMWARE_QUERY: ByteArray = byteArrayOf(0x01, 0x86.toByte(), 0xff.toByte(), 0x01, 0x00, 0x00, 0x00, 0x00)
    val DATA_QUERY: ByteArray = byteArrayOf(0x01, 0x80.toByte(), 0x33, 0x01, 0x00, 0x00, 0x00, 0x00)

    val HID_IDS: List<Pair<Int, Int>> = listOf(
        0x0c45 to 0x7401,
        0x0c45 to 0x7402,
        0x413d to 0x2107,
    )

    val SERIAL_IDS: List<Pair<Int, Int>> = listOf(
        0x1a86 to 0x5523,
        0x1a86 to 0xe025,
    )

    private val VID_PID_REGEX = Regex("^[0-9a-fA-F]{4}:[0-9a-fA-F]{4}$")

    /* ----------------------------- parseArgs ---------------------------- */

    private fun parseIntRaw(raw: JsonElement?): Int? {
        if (raw == null || raw is JsonNull) return null
        val p = raw as? JsonPrimitive ?: return null
        if (p.isString) return null
        return p.content.toIntOrNull()
    }

    fun parseArgs(
        actionRaw: JsonElement?,
        deviceIdRaw: JsonElement?,
        vidPidRaw: JsonElement?,
        interfaceRaw: JsonElement?,
        timeoutMsRaw: JsonElement?,
    ): UsbEnvArgs {
        var action = ACTION_LIST
        var deviceId: Int? = null
        var vidPid: String? = null
        var interfaceIndex: Int? = null
        var timeoutMs = DEFAULT_TIMEOUT_MS

        fun fail(error: String) = UsbEnvArgs(action, deviceId, vidPid, interfaceIndex, timeoutMs, error)

        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return fail("ERROR: action 需为字符串 list|read")
            }
            val a = p.content.trim().lowercase(Locale.ROOT)
            if (a != ACTION_LIST && a != ACTION_READ) {
                return UsbEnvArgs(
                    a.ifEmpty { ACTION_LIST },
                    deviceId, vidPid, interfaceIndex, timeoutMs,
                    "ERROR: action 仅支持 list|read",
                )
            }
            action = a
        }

        var deviceExplicit = false
        if (deviceIdRaw != null && deviceIdRaw !is JsonNull) {
            deviceExplicit = true
            val v = parseIntRaw(deviceIdRaw)
            if (v == null || v <= 0) {
                return fail("ERROR: device_id 需为正整数")
            }
            deviceId = v
        }

        var vidPidExplicit = false
        if (vidPidRaw != null && vidPidRaw !is JsonNull) {
            vidPidExplicit = true
            val p = vidPidRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return fail("ERROR: vid_pid 需为 xxxx:yyyy 的十六进制 VID:PID（4 位十六进制，如 0c45:7402）")
            }
            val pair = parseVidPid(p.content)
                ?: return fail("ERROR: vid_pid 需为 xxxx:yyyy 的十六进制 VID:PID（4 位十六进制，如 0c45:7402）")
            vidPid = normalizeVidPid(pair.first, pair.second)
        }

        if (deviceExplicit && vidPidExplicit) {
            return fail("ERROR: device_id 与 vid_pid 只能提供一个，请二选一")
        }

        var interfaceExplicit = false
        if (interfaceRaw != null && interfaceRaw !is JsonNull) {
            interfaceExplicit = true
            val v = parseIntRaw(interfaceRaw)
            if (v == null || v < 0) {
                return fail("ERROR: interface 需为非负整数")
            }
            interfaceIndex = v
        }

        var timeoutExplicit = false
        if (timeoutMsRaw != null && timeoutMsRaw !is JsonNull) {
            timeoutExplicit = true
            val v = parseIntRaw(timeoutMsRaw)
            if (v == null || v !in TIMEOUT_MS_RANGE) {
                return fail("ERROR: timeout_ms 需为 200-10000 的整数")
            }
            timeoutMs = v
        }

        if (action == ACTION_LIST && (deviceExplicit || vidPidExplicit || interfaceExplicit || timeoutExplicit)) {
            return fail("ERROR: device_id/vid_pid/interface/timeout_ms 仅支持 action=read")
        }

        return UsbEnvArgs(action, deviceId, vidPid, interfaceIndex, timeoutMs, null)
    }

    /* ------------------------------ ids --------------------------------- */

    fun familyOf(vid: Int, pid: Int): String? = when {
        HID_IDS.any { it.first == vid && it.second == pid } -> FAMILY_HID
        SERIAL_IDS.any { it.first == vid && it.second == pid } -> FAMILY_SERIAL
        else -> null
    }

    fun normalizeVidPid(vid: Int, pid: Int): String =
        String.format(Locale.ROOT, "%04x:%04x", vid, pid)

    fun parseVidPid(raw: String): Pair<Int, Int>? {
        if (!VID_PID_REGEX.matches(raw)) return null
        val parts = raw.split(':')
        if (parts.size != 2) return null
        val vid = parts[0].toIntOrNull(16) ?: return null
        val pid = parts[1].toIntOrNull(16) ?: return null
        return vid to pid
    }

    /* -------------------------- firmware table -------------------------- */

    fun firmwareProfile(firmware: String): FirmwareProfile? {
        if (firmware.take(10) in listOf("TEMPerF1.2", "TEMPerF1.4", "TEMPer1F1.")) {
            return FirmwareProfile(
                label = firmware.take(10),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 256.0,
                internalHumidityOffset = null,
                internalHumidityDivisor = null,
                externalTemperatureOffset = null,
                externalTemperatureDivisor = null,
                externalHumidityOffset = null,
                externalHumidityDivisor = null,
                sht20 = false,
            )
        }
        if (firmware.take(15) in listOf("TEMPerGold_V3.1", "TEMPerGold_V3.3", "TEMPerGold_V3.4")) {
            return FirmwareProfile(
                label = firmware.take(15),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 100.0,
                internalHumidityOffset = null,
                internalHumidityDivisor = null,
                externalTemperatureOffset = null,
                externalTemperatureDivisor = null,
                externalHumidityOffset = null,
                externalHumidityDivisor = null,
                sht20 = false,
            )
        }
        if (firmware.take(12) in listOf("TEMPerX_V3.1", "TEMPerX_V3.3")) {
            return FirmwareProfile(
                label = firmware.take(12),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 100.0,
                internalHumidityOffset = 4,
                internalHumidityDivisor = 100.0,
                externalTemperatureOffset = 10,
                externalTemperatureDivisor = 100.0,
                externalHumidityOffset = 12,
                externalHumidityDivisor = 100.0,
                sht20 = false,
            )
        }
        if (firmware.take(16) == "TEMPer2_M12_V1.3") {
            return FirmwareProfile(
                label = firmware.take(16),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 256.0,
                internalHumidityOffset = null,
                internalHumidityDivisor = null,
                externalTemperatureOffset = 4,
                externalTemperatureDivisor = 256.0,
                externalHumidityOffset = null,
                externalHumidityDivisor = null,
                sht20 = false,
            )
        }
        if (firmware.take(12) in listOf("TEMPer2_V3.7", "TEMPer2_V3.9")) {
            return FirmwareProfile(
                label = firmware.take(12),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 100.0,
                internalHumidityOffset = null,
                internalHumidityDivisor = null,
                externalTemperatureOffset = 10,
                externalTemperatureDivisor = 100.0,
                externalHumidityOffset = null,
                externalHumidityDivisor = null,
                sht20 = false,
            )
        }
        if (firmware.take(14) == "TEMPerHUM_V3.9") {
            return FirmwareProfile(
                label = firmware.take(14),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 100.0,
                internalHumidityOffset = 4,
                internalHumidityDivisor = 100.0,
                externalTemperatureOffset = 10,
                externalTemperatureDivisor = 100.0,
                externalHumidityOffset = null,
                externalHumidityDivisor = null,
                sht20 = false,
            )
        }
        if (firmware.take(16) == "TEMPer1F_H1V1.5F") {
            return FirmwareProfile(
                label = firmware.take(16),
                internalTemperatureOffset = 2,
                internalTemperatureDivisor = 1.0,
                internalHumidityOffset = 4,
                internalHumidityDivisor = 1.0,
                externalTemperatureOffset = null,
                externalTemperatureDivisor = null,
                externalHumidityOffset = null,
                externalHumidityDivisor = null,
                sht20 = true,
            )
        }
        return null
    }

    /* ----------------------------- parsing ------------------------------ */

    fun parseAt(data: ByteArray, offset: Int, divisor: Double): Double? {
        if (offset < 0 || offset + 1 >= data.size) return null
        val hi = data[offset].toInt() and 0xFF
        val lo = data[offset + 1].toInt() and 0xFF
        if (hi == NO_SENSOR_HI && lo == NO_SENSOR_LO) return null
        val raw = ((hi shl 8) or lo).toShort().toInt()
        return raw / divisor
    }

    fun parseReading(firmware: String, data: ByteArray): SensorReading {
        val profile = firmwareProfile(firmware)
            ?: return SensorReading(firmware, null, false, null, null, null, null)
        val internalTemp: Double?
        val internalHum: Double?
        if (profile.sht20) {
            val rawT = parseAt(data, profile.internalTemperatureOffset, 1.0)
            internalTemp = if (rawT == null) {
                null
            } else {
                val t = rawT.toInt() shl 2
                -46.85 + 175.72 * t / 65536.0
            }
            val rawH = parseAt(data, profile.internalHumidityOffset ?: 4, 1.0)
            internalHum = if (rawH == null) {
                null
            } else {
                val h = rawH.toInt() shl 4
                -6 + 125.0 * h / 65536.0
            }
        } else {
            internalTemp = parseAt(data, profile.internalTemperatureOffset, profile.internalTemperatureDivisor)
            internalHum = if (profile.internalHumidityOffset != null && profile.internalHumidityDivisor != null) {
                parseAt(data, profile.internalHumidityOffset, profile.internalHumidityDivisor)
            } else null
        }
        val externalTemp = if (profile.externalTemperatureOffset != null && profile.externalTemperatureDivisor != null) {
            parseAt(data, profile.externalTemperatureOffset, profile.externalTemperatureDivisor)
        } else null
        val externalHum = if (profile.externalHumidityOffset != null && profile.externalHumidityDivisor != null) {
            parseAt(data, profile.externalHumidityOffset, profile.externalHumidityDivisor)
        } else null
        return SensorReading(
            firmware = firmware,
            profileLabel = profile.label,
            recognized = true,
            internalTemperatureC = internalTemp,
            internalHumidityPct = internalHum,
            externalTemperatureC = externalTemp,
            externalHumidityPct = externalHum,
        )
    }

    /* ----------------------------- helpers ------------------------------ */

    fun sanitizeFirmware(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v in 0x20..0x7E) sb.append(v.toChar())
        }
        val trimmed = sb.toString().trim()
        return if (trimmed.length > MAX_FIRMWARE_CHARS) trimmed.substring(0, MAX_FIRMWARE_CHARS) else trimmed
    }

    fun hexOf(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }

    fun round2(v: Double): Double {
        val r = Math.round(v * 100.0) / 100.0
        return if (r == 0.0) 0.0 else r
    }

    /* ------------------------------ 文案 -------------------------------- */

    val LIMITS: List<String> = listOf(
        "只支持 TEMPer 系列 HID 型号（VID:PID 0c45:7401、0c45:7402、413d:2107）：串口版（1a86:5523、1a86:e025）与其他温湿度计、CO2 传感器不在支持范围，串口版请用 usb_serial 按文本协议读取；未列出的 VID:PID 不会出现在 list 候选里。",
        "协议按公开资料整理实现（固件查询 01 86 ff 01 00 00 00 00、数据查询 01 80 33 01 00 00 00 00，16 位大端有符号数按固件对应除数换算，0x4E 0x20 视为无传感器哨兵），未在本机真机验证；无中断 OUT 端点时改用控制传输 SET_REPORT(wValue=0x0201)，个别内核或 ROM 可能不接受；固件标识不在已知前缀表时只返回 firmware、firmwareHex 与 dataHex，不解释温湿度。",
        "需要 USB Host（OTG 转接头或直连）与显式 USB 授权：list 不打开设备、不触发权限弹窗，read 前必须先 otg_request(permission=usb)；read 会向设备发送上述两条厂商输出报告，不要用于未确认型号的设备。",
        "每次调用只取一次瞬时读数，不连续监测、不记日志、不写文件、不联网；timeout_ms 只限制每次查询等待报告的总时长，空闲判定固定 200ms，设备响应慢或需要预热时可能收到不完整数据；固件查询 0 字节立即报错，1..8 字节最多重试 10 次，最坏耗时约 11 倍 timeout_ms（默认约 22 秒）。",
        "读数精度取决于设备与探头：除数为 100 时分辨率 0.01 °C、除数为 256 时约 0.004 °C，但探头本身精度、USB 插头与手机自热、线缆与环境气流都会造成偏差；湿度探头未针对本机校准。",
        "外接温湿度只在解算表含外接字段的型号（TEMPer2、TEMPerX、TEMPerHUM 等）出现，单一探头型号对应字段为 null；0x4E 0x20 哨兵或数据长度不足同样按 null 处理，不代表 0。",
        "仅用于玩机与个人参考，不能用于医疗、食品、冷链、工业计量或任何需要校准的场合；设备必须未被其他 App 占用，claimInterface 失败或接口无中断 IN 端点时直接报错不重试。",
    )

    fun limits(): List<String> = LIMITS

    fun guideList(count: Int): String =
        if (count <= 0) {
            "未发现 TEMPer 系列 USB 设备：确认 OTG 连接与供电后重试；也可用 usb_list 查看全部 USB 设备。"
        } else {
            "发现 $count 台 TEMPer 系列候选设备：先用 otg_request(permission=usb) 授权，再用 usb_env_sensor(action=read, device_id=...) 读取温湿度；串口版（temper_serial）请改用 usb_serial。"
        }

    fun guideRead(recognized: Boolean, firmware: String): String =
        if (recognized) {
            "已按固件 $firmware 对应解算表解析温湿度；单一探头型号没有的外接字段为 null；每次调用只取一次瞬时读数，受探头精度与 USB 插头自热影响，仅供玩机与个人参考。"
        } else {
            "固件标识 ${firmware.ifEmpty { "（空）" }} 不在已知前缀表，未解释温湿度；可查看 firmwareHex 与 dataHex 核对型号。"
        }
}
