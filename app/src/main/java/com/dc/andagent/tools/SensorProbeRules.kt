package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * R164：传感器组合玩法规则（简易水平仪 + 磁力计铁磁扰动探测）。
 * 纯 JVM：不依赖 Android，不抛异常，坏输入返回 null / error 字符串。
 */
data class ProbeArgs(
    val action: String,
    val windowMs: Int,
    val baselineMs: Int,
    val durationMs: Int,
    val thresholdUt: Double,
    val error: String?,
)

data class Tilt(
    val rollDeg: Double,
    val pitchDeg: Double,
    val tiltDeg: Double,
    val gMagnitude: Double,
    val bubbleX: Double,
    val bubbleY: Double,
)

data class MetalSample(val tMs: Long, val x: Double, val y: Double, val z: Double)

data class MetalAnalysis(
    val baselineMagUt: Double,
    val baselineVec: DoubleArray,
    val currentMeanMagUt: Double,
    val peakDeltaVecUt: Double,
    val peakDeltaMagUt: Double,
    val exceedSamples: Int,
    val exceedSpanMs: Long,
    val sampleCount: Int,
    val verdict: String,
)

object SensorProbeRules {
    const val DEFAULT_WINDOW_MS = 600
    val WINDOW_MS_RANGE = 100..3000
    const val DEFAULT_BASELINE_MS = 1500
    val BASELINE_MS_RANGE = 500..5000
    const val DEFAULT_DURATION_MS = 3000
    val DURATION_MS_RANGE = 500..15000
    const val DEFAULT_THRESHOLD_UT = 8.0
    const val THRESHOLD_UT_MIN = 0.5
    const val THRESHOLD_UT_MAX = 100.0
    const val STABLE_NOISE_DEG = 0.5
    const val UNSTABLE_NOISE_DEG = 1.0
    const val MIN_BASELINE_UT = 5.0
    const val GRAVITY_MIN = 0.5
    const val GRAVITY_MAX = 60.0

    /* ----------------------------- parseArgs ---------------------------- */

    fun parseArgs(
        actionRaw: JsonElement?,
        windowMsRaw: JsonElement?,
        baselineMsRaw: JsonElement?,
        durationMsRaw: JsonElement?,
        thresholdUtRaw: JsonElement?,
    ): ProbeArgs {
        var action = "level"
        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return ProbeArgs("level", DEFAULT_WINDOW_MS, DEFAULT_BASELINE_MS, DEFAULT_DURATION_MS, DEFAULT_THRESHOLD_UT, "ERROR: action 需为字符串 level|metal")
            }
            val a = p.content.trim().lowercase(Locale.ROOT)
            if (a != "level" && a != "metal") {
                return ProbeArgs(a.ifEmpty { "level" }, DEFAULT_WINDOW_MS, DEFAULT_BASELINE_MS, DEFAULT_DURATION_MS, DEFAULT_THRESHOLD_UT, "ERROR: action 仅支持 level|metal")
            }
            action = a
        }

        var windowMs = DEFAULT_WINDOW_MS
        var windowExplicit = false
        if (windowMsRaw != null && windowMsRaw !is JsonNull) {
            windowExplicit = true
            val p = windowMsRaw as? JsonPrimitive
            val v = if (p == null || p.isString) null else p.content.toIntOrNull()
            if (v == null || v !in WINDOW_MS_RANGE) {
                return ProbeArgs(action, DEFAULT_WINDOW_MS, DEFAULT_BASELINE_MS, DEFAULT_DURATION_MS, DEFAULT_THRESHOLD_UT, "ERROR: window_ms 需为 100-3000 的整数")
            }
            windowMs = v
        }

        var baselineMs = DEFAULT_BASELINE_MS
        var baselineExplicit = false
        if (baselineMsRaw != null && baselineMsRaw !is JsonNull) {
            baselineExplicit = true
            val p = baselineMsRaw as? JsonPrimitive
            val v = if (p == null || p.isString) null else p.content.toIntOrNull()
            if (v == null || v !in BASELINE_MS_RANGE) {
                return ProbeArgs(action, windowMs, DEFAULT_BASELINE_MS, DEFAULT_DURATION_MS, DEFAULT_THRESHOLD_UT, "ERROR: baseline_ms 需为 500-5000 的整数")
            }
            baselineMs = v
        }

        var durationMs = DEFAULT_DURATION_MS
        var durationExplicit = false
        if (durationMsRaw != null && durationMsRaw !is JsonNull) {
            durationExplicit = true
            val p = durationMsRaw as? JsonPrimitive
            val v = if (p == null || p.isString) null else p.content.toIntOrNull()
            if (v == null || v !in DURATION_MS_RANGE) {
                return ProbeArgs(action, windowMs, baselineMs, DEFAULT_DURATION_MS, DEFAULT_THRESHOLD_UT, "ERROR: duration_ms 需为 500-15000 的整数")
            }
            durationMs = v
        }

        var thresholdUt = DEFAULT_THRESHOLD_UT
        var thresholdExplicit = false
        if (thresholdUtRaw != null && thresholdUtRaw !is JsonNull) {
            thresholdExplicit = true
            val p = thresholdUtRaw as? JsonPrimitive
            val v = if (p == null || p.isString) null else p.content.toDoubleOrNull()
            if (v == null || v.isNaN() || v.isInfinite() ||
                v < THRESHOLD_UT_MIN || v > THRESHOLD_UT_MAX
            ) {
                return ProbeArgs(action, windowMs, baselineMs, durationMs, DEFAULT_THRESHOLD_UT, "ERROR: threshold_ut 需为 0.5-100.0 的数")
            }
            thresholdUt = v
        }

        if (action == "level" && (baselineExplicit || durationExplicit || thresholdExplicit)) {
            return ProbeArgs(action, windowMs, baselineMs, durationMs, thresholdUt, "ERROR: baseline_ms/duration_ms/threshold_ut 仅支持 action=metal")
        }
        if (action == "metal" && windowExplicit) {
            return ProbeArgs(action, windowMs, baselineMs, durationMs, thresholdUt, "ERROR: window_ms 仅支持 action=level")
        }
        return ProbeArgs(action, windowMs, baselineMs, durationMs, thresholdUt, null)
    }

    /* ------------------------------ tilt -------------------------------- */

    fun tiltFromGravity(x: Double, y: Double, z: Double): Tilt? {
        if (x.isNaN() || y.isNaN() || z.isNaN()) return null
        if (x.isInfinite() || y.isInfinite() || z.isInfinite()) return null
        val m = kotlin.math.sqrt(x * x + y * y + z * z)
        if (m < GRAVITY_MIN || m > GRAVITY_MAX) return null
        val roll = Math.toDegrees(kotlin.math.atan2(x, kotlin.math.sqrt(y * y + z * z)))
        val pitch = Math.toDegrees(kotlin.math.atan2(y, kotlin.math.sqrt(x * x + z * z)))
        val tilt = Math.toDegrees(kotlin.math.acos((z / m).coerceIn(-1.0, 1.0)))
        return Tilt(
            rollDeg = roll,
            pitchDeg = pitch,
            tiltDeg = tilt,
            gMagnitude = m,
            bubbleX = x / m,
            bubbleY = y / m,
        )
    }

    /**
     * 重力样本是否可用于水平仪判定：有限值且模长在 0.5..60 m/s²（与 [tiltFromGravity] 同一门槛）。
     */
    fun gravitySampleValid(s: DoubleArray): Boolean {
        if (s.size < 3) return false
        val x = s[0]
        val y = s[1]
        val z = s[2]
        if (x.isNaN() || y.isNaN() || z.isNaN()) return false
        if (x.isInfinite() || y.isInfinite() || z.isInfinite()) return false
        val m = kotlin.math.sqrt(x * x + y * y + z * z)
        return m >= GRAVITY_MIN && m <= GRAVITY_MAX
    }

    /**
     * 窗口内重力方向抖动（度）：样本单位向量两两之间夹角的最大值（峰-峰）。
     * 用方向夹角而不是倾角标量的极差——同倾角反向摆动（如 +30° 与 -30°）倾角极差为 0，
     * 但方向明显在晃，必须判不稳定。
     *
     * 任一非有限或模长越界（< 0.5 或 > 60 m/s²）的样本都会让整窗不可信，直接返回 null
     * （缺样本与越界样本都不参与方向统计，禁止据此给出水平结论）。
     */
    fun directionSpreadDeg(samples: List<DoubleArray>): Double? {
        if (samples.isEmpty()) return null
        val unit = ArrayList<DoubleArray>()
        for (s in samples) {
            if (!gravitySampleValid(s)) return null
            val x = s[0]
            val y = s[1]
            val z = s[2]
            val m = kotlin.math.sqrt(x * x + y * y + z * z)
            unit.add(doubleArrayOf(x / m, y / m, z / m))
        }
        var max = 0.0
        for (i in unit.indices) {
            val a = unit[i]
            for (j in i + 1 until unit.size) {
                val b = unit[j]
                val dot = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1.0, 1.0)
                val ang = Math.toDegrees(kotlin.math.acos(dot))
                if (ang > max) max = ang
            }
        }
        return max
    }

    /**
     * 上报给调用方的窗口抖动：窗口样本异常（spread=null）或重力模长不合理时统一记 0，
     * 避免在 verdict=implausible 时给出看似可用的抖动数值（与工具描述「noiseDeg 记 0」一致）。
     */
    fun levelNoiseDeg(spreadDeg: Double?, gPlausible: Boolean): Double =
        if (spreadDeg == null || !gPlausible) 0.0 else spreadDeg

    fun isStable(
        noiseDeg: Double,
        gPlausible: Boolean = true,
        windowAnomalous: Boolean = false,
    ): Boolean = !windowAnomalous && gPlausible && noiseDeg <= STABLE_NOISE_DEG

    fun gravityPlausible(gMagnitude: Double): Boolean =
        !gMagnitude.isNaN() && gMagnitude >= 5.0 && gMagnitude <= 15.0

    fun levelVerdict(
        tiltDeg: Double,
        noiseDeg: Double,
        gPlausible: Boolean = true,
        windowAnomalous: Boolean = false,
    ): String = when {
        windowAnomalous || !gPlausible -> "implausible"
        noiseDeg > UNSTABLE_NOISE_DEG -> "unstable"
        tiltDeg.isNaN() -> "tilted"
        tiltDeg <= 0.5 -> "very_level"
        tiltDeg <= 1.5 -> "level"
        tiltDeg <= 3.0 -> "slight"
        else -> "tilted"
    }

    fun levelVerdictText(verdict: String): String = when (verdict) {
        "very_level" -> "几乎完全水平"
        "level" -> "基本水平"
        "slight" -> "略有倾斜"
        "tilted" -> "明显倾斜"
        "unstable" -> "读数不稳定（采样期间在移动）"
        "implausible" -> "读数异常（重力模长异常或窗口内存在越界样本），无法判断是否水平"
        else -> "未知"
    }

    fun levelGuide(verdict: String): String {
        val base = when (verdict) {
            "unstable" -> "读数不稳定：请把手机放在稳固平面、保持静止 1 秒后再测；结果依赖加速度计出厂零点，建议先做校准"
            "very_level", "level" -> "已水平：当前倾斜在可接受范围内；结果依赖加速度计出厂零点与手机壳，建议先做校准"
            "slight", "tilted" -> "可垫薄片调整，或用 roll/pitch 方向找低的一侧；结果依赖加速度计出厂零点与手机壳，建议先做校准"
            "implausible" -> "读数异常（重力模长偏离 9.8 m/s² 或窗口内出现非有限/模长越界的样本）：请把手机放在稳固平面静止后重测；若持续异常，可能是设备在加速运动或传感器故障；结果依赖加速度计出厂零点，建议先做校准"
            else -> "请放在稳固平面重测；结果依赖加速度计出厂零点，建议先做校准"
        }
        return base
    }

    /* ------------------------------ metal ------------------------------- */

    fun meanVector(samples: List<DoubleArray>): DoubleArray? {
        var count = 0
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (s in samples) {
            if (s.size < 3) continue
            val x = s[0]
            val y = s[1]
            val z = s[2]
            if (x.isNaN() || y.isNaN() || z.isNaN()) continue
            if (x.isInfinite() || y.isInfinite() || z.isInfinite()) continue
            sx += x
            sy += y
            sz += z
            count++
        }
        if (count == 0) return null
        return doubleArrayOf(sx / count, sy / count, sz / count)
    }

    fun magnitude(v: DoubleArray): Double {
        var sum = 0.0
        for (e in v) sum += e * e
        return kotlin.math.sqrt(sum)
    }

    fun analyzeMetal(
        baseline: DoubleArray,
        samples: List<MetalSample>,
        thresholdUt: Double,
    ): MetalAnalysis? {
        if (baseline.size < 3) return null
        for (i in 0 until 3) {
            if (baseline[i].isNaN() || baseline[i].isInfinite()) return null
        }
        val baselineMag = magnitude(baseline)
        if (baselineMag.isNaN() || baselineMag < MIN_BASELINE_UT) return null
        if (samples.isEmpty()) return null
        if (thresholdUt.isNaN() || thresholdUt <= 0.0) return null

        val bx = baseline[0]
        val by = baseline[1]
        val bz = baseline[2]
        var peakVec = 0.0
        var peakMag = 0.0
        var exceedSamples = 0
        var minExceedT = Long.MAX_VALUE
        var maxExceedT = Long.MIN_VALUE
        var validCount = 0
        val validArrays = ArrayList<DoubleArray>()
        for (s in samples) {
            if (s.x.isNaN() || s.y.isNaN() || s.z.isNaN()) continue
            if (s.x.isInfinite() || s.y.isInfinite() || s.z.isInfinite()) continue
            validCount++
            validArrays.add(doubleArrayOf(s.x, s.y, s.z))
            val dx = s.x - bx
            val dy = s.y - by
            val dz = s.z - bz
            val deltaVec = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            val sampleMag = kotlin.math.sqrt(s.x * s.x + s.y * s.y + s.z * s.z)
            val deltaMag = kotlin.math.abs(sampleMag - baselineMag)
            if (deltaVec > peakVec) peakVec = deltaVec
            if (deltaMag > peakMag) peakMag = deltaMag
            if (deltaVec >= thresholdUt) {
                exceedSamples++
                if (s.tMs < minExceedT) minExceedT = s.tMs
                if (s.tMs > maxExceedT) maxExceedT = s.tMs
            }
        }
        if (validCount == 0) return null
        val mean = meanVector(validArrays) ?: return null
        val currentMeanMag = magnitude(mean)
        val span = if (exceedSamples >= 2) maxExceedT - minExceedT else 0L
        val verdict = metalVerdict(peakVec, thresholdUt)
        return MetalAnalysis(
            baselineMagUt = baselineMag,
            baselineVec = doubleArrayOf(bx, by, bz),
            currentMeanMagUt = currentMeanMag,
            peakDeltaVecUt = peakVec,
            peakDeltaMagUt = peakMag,
            exceedSamples = exceedSamples,
            exceedSpanMs = span,
            sampleCount = validCount,
            verdict = verdict,
        )
    }

    fun metalVerdict(peakDeltaVecUt: Double, thresholdUt: Double): String = when {
        peakDeltaVecUt < thresholdUt -> "none"
        peakDeltaVecUt < 3.0 * thresholdUt -> "weak"
        else -> "strong"
    }

    fun metalVerdictText(verdict: String): String = when (verdict) {
        "none" -> "未检出明显扰动"
        "weak" -> "矢量变化超过本工具弱扰动阈值（可能有铁磁物体靠近，也可能是手机姿态变化）"
        "strong" -> "矢量变化超过本工具强扰动阈值（原因未确定：可能是磁体/铁磁物体靠近，也可能是手机转动或姿态改变）"
        else -> "未知"
    }

    fun metalGuide(
        verdict: String,
        accuracy: String,
        fieldPlausible: Boolean,
    ): String {
        val parts = ArrayList<String>()
        if (accuracy == "unreliable" || accuracy == "low") {
            parts.add("磁力计精度偏低，请先做 8 字校准")
        }
        if (!fieldPlausible) {
            parts.add("基线场强超出本工具参考区间 20–80 µT（地表地磁常见 25–65 µT），可能靠近磁体/磁吸配件或未校准")
        }
        when (verdict) {
            "none" -> parts.add("未检出明显扰动：保持与基线采样相同的姿态，贴近目标缓慢扫动并对比基线，静态测量灵敏度有限")
            "weak", "strong" -> parts.add("请保持与基线采样时相同的手机姿态（转动手机本身会产生矢量差），并取下磁吸保护壳/支架、远离手机自身磁铁后复测")
            else -> parts.add("可贴近目标缓慢扫动并对比基线，必要时先做 8 字校准")
        }
        return parts.joinToString("；")
    }

    fun metalFieldPlausible(baselineMagUt: Double): Boolean =
        !baselineMagUt.isNaN() && baselineMagUt >= 20.0 && baselineMagUt <= 80.0

    fun metalFieldNote(baselineMagUt: Double, plausible: Boolean): String =
        if (plausible) {
            "基线场强位于本工具参考区间 20–80 µT 内（地表地磁常见 25–65 µT）"
        } else {
            "基线场强（${round2(baselineMagUt)} µT）超出本工具参考区间 20–80 µT，可能靠近磁体/磁吸配件或未校准"
        }

    fun accuracyLabel(accuracy: Int): String = when (accuracy) {
        0 -> "unreliable"
        1 -> "low"
        2 -> "medium"
        3 -> "high"
        else -> "unknown"
    }

    fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    val LIMITS: List<String> = listOf(
        "水平仪依赖加速度计出厂零点与放置面，未做校准；手机壳/摄像头凸起会让实际不水平。",
        "tiltDeg 是重力方向与屏幕 +z 轴夹角（平放朝上 0°、倒扣 180°），不代表相对桌面的绝对水平。",
        "磁力计只能感知铁磁物体/磁体/通电导线对地磁的扰动，且对手机姿态变化敏感（基线采样与探测采样须保持同一姿态，转动手机也会产生矢量差）；铜铝等非铁磁金属几乎无响应（不做涡流探测）。",
        "灵敏度远低于专业金属探测仪，不保证探测距离与深度，不能识别金属种类。",
        "手机自身扬声器磁铁、磁吸保护壳/支架会污染基线；探测时应取下磁吸配件。",
        "磁力计精度受系统校准影响，accuracy 为 unreliable/low 时应先做 8 字校准。",
        "仅用于趣味/粗测（桌面是否水平、铁磁物体是否靠近），不作计量、安检或探测设备的依据。",
    )
}
