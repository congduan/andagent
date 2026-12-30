package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 电子水平仪与磁力计金属扰动规则（倾角解算 + 基线编解码 + 统计）。
 * 纯 JVM：不依赖 Android，不抛异常，坏输入返回 error 字符串或 null。
 */
data class TiltLevelArgs(
    val action: String,
    val durationMs: Int,
    val sampleMs: Int,
    val toleranceDeg: Double,
    val metalThresholdPct: Double,
    val error: String?,
)

data class TiltAngles(
    val tiltDeg: Double,
    val pitchDeg: Double,
    val rollDeg: Double,
    val lowSideDeg: Double?,
)

data class BaselineInfo(val baselineUt: Double, val calibratedAtMs: Long)

data class MetalDelta(val deltaUt: Double, val deltaPct: Double, val disturbed: Boolean)

object TiltLevelRules {
    const val ACTION_STATUS = "status"
    const val ACTION_MEASURE = "measure"
    const val ACTION_CALIBRATE = "calibrate"
    const val ACTION_CLEAR = "clear"

    const val KV_NAMESPACE = "tilt_level"
    const val KV_KEY_BASELINE = "magnet_baseline"

    const val DEFAULT_DURATION_MS = 3000
    val DURATION_MS_RANGE = 1000..30000
    const val DEFAULT_SAMPLE_MS = 100
    val SAMPLE_MS_RANGE = 50..1000
    const val DEFAULT_TOLERANCE_DEG = 1.0
    val TOLERANCE_DEG_RANGE = 0.1..15.0
    const val DEFAULT_METAL_THRESHOLD_PCT = 15.0
    val METAL_THRESHOLD_PCT_RANGE = 1.0..100.0

    const val MIN_ACCEL_NORM = 1.0
    const val LEVEL = "level"
    const val TILTED = "tilted"

    /* ----------------------------- parseArgs ---------------------------- */

    private fun parseIntRaw(raw: JsonElement?): Int? {
        if (raw == null || raw is JsonNull) return null
        val p = raw as? JsonPrimitive ?: return null
        if (p.isString) return null
        return p.content.toIntOrNull()
    }

    private fun parseDoubleRaw(raw: JsonElement?): Double? {
        if (raw == null || raw is JsonNull) return null
        val p = raw as? JsonPrimitive ?: return null
        if (p.isString) return null
        return p.content.toDoubleOrNull()
    }

    fun parseArgs(
        actionRaw: JsonElement?,
        durationMsRaw: JsonElement?,
        sampleMsRaw: JsonElement?,
        toleranceDegRaw: JsonElement?,
        metalThresholdPctRaw: JsonElement?,
    ): TiltLevelArgs {
        var action = ACTION_STATUS
        var durationMs = DEFAULT_DURATION_MS
        var sampleMs = DEFAULT_SAMPLE_MS
        var toleranceDeg = DEFAULT_TOLERANCE_DEG
        var metalThresholdPct = DEFAULT_METAL_THRESHOLD_PCT

        fun fail(error: String) = TiltLevelArgs(
            action, durationMs, sampleMs, toleranceDeg, metalThresholdPct, error,
        )

        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return fail("ERROR: action 需为字符串 status|measure|calibrate|clear")
            }
            val a = p.content.trim().lowercase(Locale.ROOT)
            if (a != ACTION_STATUS && a != ACTION_MEASURE && a != ACTION_CALIBRATE && a != ACTION_CLEAR) {
                return TiltLevelArgs(
                    a.ifEmpty { ACTION_STATUS },
                    durationMs, sampleMs, toleranceDeg, metalThresholdPct,
                    "ERROR: action 仅支持 status|measure|calibrate|clear",
                )
            }
            action = a
        }

        var durationExplicit = false
        if (durationMsRaw != null && durationMsRaw !is JsonNull) {
            durationExplicit = true
            val v = parseIntRaw(durationMsRaw)
            if (v == null || v !in DURATION_MS_RANGE) {
                return fail("ERROR: duration_ms 需为 1000-30000 的整数")
            }
            durationMs = v
        }

        var sampleExplicit = false
        if (sampleMsRaw != null && sampleMsRaw !is JsonNull) {
            sampleExplicit = true
            val v = parseIntRaw(sampleMsRaw)
            if (v == null || v !in SAMPLE_MS_RANGE) {
                return fail("ERROR: sample_ms 需为 50-1000 的整数")
            }
            sampleMs = v
        }

        var toleranceExplicit = false
        if (toleranceDegRaw != null && toleranceDegRaw !is JsonNull) {
            toleranceExplicit = true
            val v = parseDoubleRaw(toleranceDegRaw)
            if (v == null || v.isNaN() || v.isInfinite() ||
                v < TOLERANCE_DEG_RANGE.start || v > TOLERANCE_DEG_RANGE.endInclusive
            ) {
                return fail("ERROR: tolerance_deg 需为 0.1-15 的数")
            }
            toleranceDeg = v
        }

        var metalExplicit = false
        if (metalThresholdPctRaw != null && metalThresholdPctRaw !is JsonNull) {
            metalExplicit = true
            val v = parseDoubleRaw(metalThresholdPctRaw)
            if (v == null || v.isNaN() || v.isInfinite() ||
                v < METAL_THRESHOLD_PCT_RANGE.start || v > METAL_THRESHOLD_PCT_RANGE.endInclusive
            ) {
                return fail("ERROR: metal_threshold_pct 需为 1-100 的数")
            }
            metalThresholdPct = v
        }

        if ((action == ACTION_CALIBRATE || action == ACTION_CLEAR) &&
            (durationExplicit || sampleExplicit || toleranceExplicit || metalExplicit)
        ) {
            return fail("ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure")
        }
        if (action == ACTION_STATUS && (durationExplicit || sampleExplicit)) {
            return fail("ERROR: duration_ms/sample_ms 仅支持 action=measure")
        }
        return TiltLevelArgs(action, durationMs, sampleMs, toleranceDeg, metalThresholdPct, null)
    }

    /* ------------------------------ tilt -------------------------------- */

    private fun clampUnit(v: Double): Double = when {
        v < -1.0 -> -1.0
        v > 1.0 -> 1.0
        else -> v
    }

    fun computeTilt(ax: Double, ay: Double, az: Double): TiltAngles? {
        if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return null
        val norm = sqrt(ax * ax + ay * ay + az * az)
        if (!norm.isFinite() || norm < MIN_ACCEL_NORM) return null
        val ux = clampUnit(ax / norm)
        val uy = clampUnit(ay / norm)
        val uz = clampUnit(az / norm)
        val tiltDeg = Math.toDegrees(acos(uz))
        val pitchDeg = Math.toDegrees(asin(uy))
        val rollDeg = Math.toDegrees(asin(ux))
        val horizontal = sqrt(ux * ux + uy * uy)
        val lowSideDeg: Double? = if (horizontal < 1e-6) {
            null
        } else {
            var d = Math.toDegrees(atan2(-uy, -ux))
            d %= 360.0
            if (d < 0.0) d += 360.0
            if (d == 0.0) d = 0.0
            d
        }
        return TiltAngles(tiltDeg, pitchDeg, rollDeg, lowSideDeg)
    }

    fun classifyTilt(tiltDeg: Double, toleranceDeg: Double): String =
        if (tiltDeg <= toleranceDeg) LEVEL else TILTED

    fun fieldMagnitude(mx: Double, my: Double, mz: Double): Double? {
        if (!mx.isFinite() || !my.isFinite() || !mz.isFinite()) return null
        val mag = sqrt(mx * mx + my * my + mz * mz)
        if (!mag.isFinite() || mag <= 0.0) return null
        return mag
    }

    /* ---------------------------- baseline ------------------------------ */

    fun encodeBaseline(baselineUt: Double, calibratedAtMs: Long): JsonObject = buildJsonObject {
        put("baselineUt", baselineUt)
        put("calibratedAtMs", calibratedAtMs)
    }

    fun decodeBaseline(el: JsonElement?): BaselineInfo? {
        val obj = el as? JsonObject ?: return null
        val utPrim = obj["baselineUt"] as? JsonPrimitive ?: return null
        if (utPrim.isString) return null
        val baselineUt = utPrim.content.toDoubleOrNull() ?: return null
        if (!baselineUt.isFinite() || baselineUt <= 0.0) return null
        val atPrim = obj["calibratedAtMs"] as? JsonPrimitive ?: return null
        if (atPrim.isString) return null
        val calibratedAtMs = atPrim.content.toLongOrNull() ?: return null
        if (calibratedAtMs < 0L) return null
        return BaselineInfo(baselineUt, calibratedAtMs)
    }

    /* --------------------------- metal delta ---------------------------- */

    fun metalDelta(fieldUt: Double, baselineUt: Double, thresholdPct: Double): MetalDelta? {
        if (!fieldUt.isFinite() || !baselineUt.isFinite() || !thresholdPct.isFinite()) return null
        if (baselineUt <= 0.0 || fieldUt < 0.0) return null
        val deltaUt = fieldUt - baselineUt
        val deltaPct = deltaUt / baselineUt * 100.0
        if (!deltaPct.isFinite()) return null
        return MetalDelta(deltaUt, deltaPct, abs(deltaPct) >= thresholdPct)
    }

    /* ----------------------------- rounding ----------------------------- */

    fun round1(v: Double): Double {
        val r = Math.round(v * 10.0) / 10.0
        return if (r == 0.0) 0.0 else r
    }

    fun round2(v: Double): Double {
        val r = Math.round(v * 100.0) / 100.0
        return if (r == 0.0) 0.0 else r
    }

    fun round3(v: Double): Double {
        val r = Math.round(v * 1000.0) / 1000.0
        return if (r == 0.0) 0.0 else r
    }

    fun roundSide(v: Double): Double {
        val r = round1(v)
        return if (r >= 360.0) 0.0 else r
    }

    /* ------------------------------ stats ------------------------------- */

    class TiltStats(
        private val toleranceDeg: Double,
        private val baselineUt: Double?,
        private val metalThresholdPct: Double,
    ) {
        var ticks: Int = 0
        var tiltSamples: Int = 0
        var magSamples: Int = 0
        var levelSamples: Int = 0
        var disturbedSamples: Int = 0
        var minTiltDeg: Double? = null
        var maxTiltDeg: Double? = null
        var minFieldUt: Double? = null
        var maxFieldUt: Double? = null

        private var sumTilt: Double = 0.0
        private var sumSqTilt: Double = 0.0
        private var sumPitch: Double = 0.0
        private var sumRoll: Double = 0.0
        private var sumField: Double = 0.0
        private var peakDeltaPctValue: Double? = null
        private var peakDeltaUtValue: Double? = null

        val meanTiltDeg: Double? get() = if (tiltSamples == 0) null else sumTilt / tiltSamples

        val stdTiltDeg: Double?
            get() {
                if (tiltSamples == 0) return null
                val mean = sumTilt / tiltSamples
                val variance = sumSqTilt / tiltSamples - mean * mean
                return sqrt(max(0.0, variance))
            }

        val meanPitchDeg: Double? get() = if (tiltSamples == 0) null else sumPitch / tiltSamples
        val meanRollDeg: Double? get() = if (tiltSamples == 0) null else sumRoll / tiltSamples
        val levelRatio: Double? get() = if (tiltSamples == 0) null else levelSamples.toDouble() / tiltSamples
        val meanFieldUt: Double? get() = if (magSamples == 0) null else sumField / magSamples
        val peakMetalDeltaPct: Double? get() = peakDeltaPctValue
        val peakMetalDeltaUt: Double? get() = peakDeltaUtValue
        val metalDisturbed: Boolean?
            get() = if (baselineUt == null || magSamples == 0) null else disturbedSamples > 0

        fun record(ax: Double?, ay: Double?, az: Double?, mx: Double?, my: Double?, mz: Double?) {
            ticks++
            if (ax != null && ay != null && az != null) {
                val angles = computeTilt(ax, ay, az)
                if (angles != null) {
                    tiltSamples++
                    val tilt = angles.tiltDeg
                    sumTilt += tilt
                    sumSqTilt += tilt * tilt
                    sumPitch += angles.pitchDeg
                    sumRoll += angles.rollDeg
                    val mn = minTiltDeg
                    if (mn == null || tilt < mn) minTiltDeg = tilt
                    val mxT = maxTiltDeg
                    if (mxT == null || tilt > mxT) maxTiltDeg = tilt
                    if (tilt <= toleranceDeg) levelSamples++
                }
            }
            if (mx != null && my != null && mz != null) {
                val field = fieldMagnitude(mx, my, mz)
                if (field != null) {
                    magSamples++
                    sumField += field
                    val mn = minFieldUt
                    if (mn == null || field < mn) minFieldUt = field
                    val mxF = maxFieldUt
                    if (mxF == null || field > mxF) maxFieldUt = field
                    val base = baselineUt
                    if (base != null) {
                        val delta = metalDelta(field, base, metalThresholdPct)
                        if (delta != null) {
                            if (delta.disturbed) disturbedSamples++
                            val prevPct = peakDeltaPctValue
                            if (prevPct == null || abs(delta.deltaPct) > abs(prevPct)) {
                                peakDeltaPctValue = delta.deltaPct
                                peakDeltaUtValue = delta.deltaUt
                            }
                        }
                    }
                }
            }
        }
    }

    /* ------------------------------ 文案 -------------------------------- */

    val LIMITS: List<String> = listOf(
        "加速度计读数是重力与运动加速度的叠加：运动、抖动、振动或手部晃动会污染倾角与 pitch/roll，测量时请保持机身静止；|a| < 1.0 m/s²（自由落体或异常）的样本会被忽略。",
        "tiltDeg 是机身 +Z（屏幕法线）与竖直向上方向的夹角（0°=屏朝上水平，180°=屏朝下水平）；pitchDeg/rollDeg 是 +Y/+X 轴相对水平面的仰角（-90°..90°），绕 Z 轴的水平转向不影响它们，也不代表罗盘方位。",
        "角度输出保留 1 位小数、磁场保留 2 位小数，但 level/tilted 与金属扰动判定均用未舍入原值；tolerance_deg 默认 1.0° 只是经验阈值，手机外壳与传感器零点偏差会使读数偏移，需要精确水平请先用已知平面核对。",
        "只在 duration_ms 窗口内定时采样（最长 30 秒），不是后台常驻监听；ticks 是实际评估次数（按 sample_ms 计划偏移评估并在窗口末再评估一次，受调度延迟影响），每次评估用当时缓存的最新读数；窗口内没有有效加速度计样本时提前报错不生成 JSON。",
        "磁力计读数受地磁倾角、附近铁磁物体、扬声器/磁吸配件与握持姿态影响；基线仅存本机 KV tilt_level/magnet_baseline（calibrate 写入、clear 删除），校准时应远离金属与磁吸配件，换保护壳或移动到新环境后需重新 calibrate。",
        "金属扰动只按磁场总量相对基线的偏移百分比判断（|deltaPct| >= metal_threshold_pct 记为 disturbed），不能区分金属种类、不能换算距离或定位，也不能发现不扰动磁场的非铁磁金属；不是安检或探测仪表，仅供玩机参考。",
        "倾角与磁场仅供个人参考，不用于工程测绘、施工定位、医疗或任何安全用途；status 只反映调用瞬间读数，measure 只统计窗口内样本；stdTiltDeg 是总体标准差（除以样本数），只有 1 个样本时为 0.0 不代表稳定。",
    )

    fun limits(): List<String> = LIMITS

    fun guideStatus(levelState: String, hasMag: Boolean, hasBaseline: Boolean, disturbed: Boolean?): String {
        val levelPart = if (levelState == LEVEL) {
            "当前已水平（tiltDeg 不超过 tolerance_deg）"
        } else {
            "当前未水平（tiltDeg 超过 tolerance_deg），可参照 pitchDeg/rollDeg 与 lowSideDeg 把较低一侧垫高"
        }
        val metalPart = when {
            !hasMag -> "；没有有效磁力计读数，无法判断金属扰动"
            !hasBaseline -> "；尚无磁力计基线，可把手机放在远离金属处调用 action=calibrate 记录基线后再判断金属扰动"
            disturbed == true -> "；磁场总量相对基线偏移达到 metal_threshold_pct，记为 disturbed（可能有铁磁物体靠近，不能区分金属种类或换算距离）"
            else -> "；磁场总量相对基线偏移未达到 metal_threshold_pct，未发现明显扰动"
        }
        return levelPart + metalPart + "；status 只反映调用瞬间读数。"
    }

    fun guideMeasure(
        tiltSamples: Int,
        magSamples: Int,
        levelRatio: Double?,
        metalDisturbed: Boolean?,
    ): String {
        if (tiltSamples <= 0) {
            return "窗口内没有有效加速度计样本：请确认设备有加速度计并保持机身平稳后重试。"
        }
        val tiltPart = buildString {
            append("窗口内共 $tiltSamples 个有效加速度计样本")
            if (levelRatio != null) {
                append("，水平样本占比 ${round3(levelRatio)}")
            }
            append("；")
        }
        val metalPart = when {
            magSamples <= 0 -> "没有有效磁力计读数（无磁力计或未收到数据），无法判断金属扰动。"
            metalDisturbed == null -> "有 $magSamples 个有效磁力计样本，但尚无基线：可先调用 action=calibrate 记录基线再 measure 观察金属扰动。"
            metalDisturbed -> "磁力计 $magSamples 个样本中检测到相对基线超出 metal_threshold_pct 的扰动（仅按磁场总量偏移判断，不能区分金属种类或换算距离）。"
            else -> "磁力计 $magSamples 个样本均未超出金属扰动阈值。"
        }
        return tiltPart + metalPart
    }

    fun guideCalibrate(baselineUt: Double): String =
        "已把当前磁场总量 ${round2(baselineUt)} µT 存为基线：之后可用 status/measure 观察相对基线的偏移；基线受握持姿态、保护壳与附近金属影响，换壳或移动到新环境后请重新 calibrate。"

    fun guideClear(cleared: Boolean): String =
        if (cleared) {
            "已删除磁力计基线：之后 status/measure 的 metal 字段为 null，直到重新 calibrate。"
        } else {
            "当前没有已保存的磁力计基线，无需清除；可先调用 action=calibrate 记录基线。"
        }
}
