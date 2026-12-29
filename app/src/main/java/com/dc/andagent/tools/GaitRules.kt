package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * R165：加速度计步态检测规则（步数 / 步频 / 节律规整度）。
 * 纯 JVM：不依赖 Android，不抛异常，坏输入返回 null / error 字符串。
 */
data class GaitSample(val tMs: Long, val x: Double, val y: Double, val z: Double)

data class GaitArgs(val durationMs: Int, val error: String?)

data class GaitAnalysis(
    val stepCount: Int,
    val cadenceSpm: Double?,
    val intervalMeanMs: Double?,
    val intervalStdMs: Double?,
    val intervalCv: Double?,
    val intervalMinMs: Long?,
    val intervalMaxMs: Long?,
    val amplitudeMean: Double?,
    val amplitudeMax: Double?,
    val motionStd: Double,
    val regularity: String,
    val verdict: String,
    val sampleCount: Int,
    val spanMs: Long,
    val effectiveRateHz: Double?,
)

object GaitRules {
    const val DEFAULT_DURATION_MS = 10000
    val DURATION_MS_RANGE = 3000..30000
    const val MIN_VALID_SAMPLES = 20
    const val MIN_SPAN_MS = 1000L
    const val MAG_MIN = 0.5
    const val MAG_MAX = 60.0
    const val BASELINE_HALF_WINDOW_MS = 400L
    const val MIN_STEP_AMPLITUDE = 0.5
    const val REFRACTORY_MS = 250L
    const val STATIONARY_STD = 0.25
    const val MIN_STEPS_FOR_VERDICT = 6
    const val CV_REGULAR = 0.15
    const val CV_IRREGULAR = 0.35
    const val CADENCE_SLOW_MAX = 80.0
    const val CADENCE_WALK_MAX = 130.0
    const val CADENCE_BRISK_MAX = 160.0

    /* ----------------------------- parseArgs ---------------------------- */

    fun parseArgs(durationMsRaw: JsonElement?): GaitArgs {
        if (durationMsRaw == null || durationMsRaw is JsonNull) {
            return GaitArgs(DEFAULT_DURATION_MS, null)
        }
        val p = durationMsRaw as? JsonPrimitive
        val v = if (p == null || p.isString) null else p.content.toIntOrNull()
        if (v == null || v !in DURATION_MS_RANGE) {
            return GaitArgs(DEFAULT_DURATION_MS, "ERROR: duration_ms 需为 3000-30000 的整数")
        }
        return GaitArgs(v, null)
    }

    /* ------------------------------ analyze ----------------------------- */

    private data class Step(val tMs: Long, val amplitude: Double)

    fun analyze(samples: List<GaitSample>): GaitAnalysis? {
        if (samples.isEmpty()) return null

        // 1. 过滤有效样本：有限值、模长在 0.5..60 m/s²、时间戳不早于上一有效样本。
        val ts = ArrayList<Long>()
        val ms = ArrayList<Double>()
        var lastT = Long.MIN_VALUE
        for (s in samples) {
            if (s.x.isNaN() || s.y.isNaN() || s.z.isNaN()) continue
            if (s.x.isInfinite() || s.y.isInfinite() || s.z.isInfinite()) continue
            val m = kotlin.math.sqrt(s.x * s.x + s.y * s.y + s.z * s.z)
            if (m.isNaN() || m.isInfinite()) continue
            if (m < MAG_MIN || m > MAG_MAX) continue
            if (ts.isNotEmpty() && s.tMs < lastT) continue
            ts.add(s.tMs)
            ms.add(m)
            lastT = s.tMs
        }
        val n = ts.size
        if (n < MIN_VALID_SAMPLES) return null
        val span = ts[n - 1] - ts[0]
        if (span < MIN_SPAN_MS) return null

        // 2. 峰值检测：m[i] >= m[i-1] && m[i] > m[i+1]（平台段取平台最后一个样本）。
        //    仅当平台最左端存在严格更低的左侧样本（真有上升沿）时才接受，避免把下降沿平台末端误判为新峰。
        val steps = ArrayList<Step>()
        for (i in 1 until n - 1) {
            val mi = ms[i]
            if (!(mi >= ms[i - 1] && mi > ms[i + 1])) continue
            var s = i
            while (s > 0 && ms[s - 1] == mi) s--
            if (s == 0 || ms[s - 1] >= mi) continue
            val ti = ts[i]
            var sum = 0.0
            var count = 0
            for (j in 0 until n) {
                if (j == i) continue
                if (kotlin.math.abs(ts[j] - ti) <= BASELINE_HALF_WINDOW_MS) {
                    sum += ms[j]
                    count++
                }
            }
            if (count == 0) continue
            val amplitude = mi - sum / count
            if (amplitude < MIN_STEP_AMPLITUDE) continue
            if (steps.isNotEmpty()) {
                val last = steps[steps.size - 1]
                if (ti - last.tMs < REFRACTORY_MS) {
                    if (amplitude > last.amplitude) {
                        steps[steps.size - 1] = Step(ti, amplitude)
                    }
                    continue
                }
            }
            steps.add(Step(ti, amplitude))
        }

        // 3. 步频与相邻步间隔统计。
        val stepCount = steps.size
        var cadenceSpm: Double? = null
        var intervalMeanMs: Double? = null
        var intervalStdMs: Double? = null
        var intervalCv: Double? = null
        var intervalMinMs: Long? = null
        var intervalMaxMs: Long? = null
        if (stepCount >= 2) {
            val intervals = LongArray(stepCount - 1) { steps[it + 1].tMs - steps[it].tMs }
            var sum = 0.0
            for (iv in intervals) sum += iv.toDouble()
            val mean = sum / intervals.size
            var acc = 0.0
            for (iv in intervals) {
                val d = iv - mean
                acc += d * d
            }
            val std = kotlin.math.sqrt(acc / intervals.size)
            intervalMeanMs = mean
            intervalStdMs = std
            intervalCv = if (mean <= 0.0) null else std / mean
            var minIv = intervals[0]
            var maxIv = intervals[0]
            for (iv in intervals) {
                if (iv < minIv) minIv = iv
                if (iv > maxIv) maxIv = iv
            }
            intervalMinMs = minIv
            intervalMaxMs = maxIv
            val stepSpan = steps[stepCount - 1].tMs - steps[0].tMs
            cadenceSpm = if (stepSpan <= 0L) null else (stepCount - 1) * 60000.0 / stepSpan
        }

        // 4. 幅值统计。
        var amplitudeMean: Double? = null
        var amplitudeMax: Double? = null
        if (stepCount > 0) {
            var sum = 0.0
            var maxA = steps[0].amplitude
            for (st in steps) {
                sum += st.amplitude
                if (st.amplitude > maxA) maxA = st.amplitude
            }
            amplitudeMean = sum / stepCount
            amplitudeMax = maxA
        }

        // 5. 窗口内模长总体标准差。
        var magSum = 0.0
        for (m in ms) magSum += m
        val magMean = magSum / n
        var magAcc = 0.0
        for (m in ms) {
            val d = m - magMean
            magAcc += d * d
        }
        val motionStd = kotlin.math.sqrt(magAcc / n)

        val regularity = regularityFor(stepCount, intervalCv)
        val verdict = when {
            stepCount == 0 -> if (motionStd < STATIONARY_STD) "stationary" else "no_steps"
            stepCount < MIN_STEPS_FOR_VERDICT -> "insufficient_steps"
            regularity == "irregular" -> "irregular"
            else -> cadenceBand(cadenceSpm ?: 0.0)
        }
        val effectiveRateHz = if (span <= 0L) null else (n - 1) * 1000.0 / span

        return GaitAnalysis(
            stepCount = stepCount,
            cadenceSpm = cadenceSpm,
            intervalMeanMs = intervalMeanMs,
            intervalStdMs = intervalStdMs,
            intervalCv = intervalCv,
            intervalMinMs = intervalMinMs,
            intervalMaxMs = intervalMaxMs,
            amplitudeMean = amplitudeMean,
            amplitudeMax = amplitudeMax,
            motionStd = motionStd,
            regularity = regularity,
            verdict = verdict,
            sampleCount = n,
            spanMs = span,
            effectiveRateHz = effectiveRateHz,
        )
    }

    /* ---------------------------- 分类与分档 ---------------------------- */

    fun cadenceBand(cadenceSpm: Double): String = when {
        cadenceSpm < CADENCE_SLOW_MAX -> "slow"
        cadenceSpm < CADENCE_WALK_MAX -> "walking"
        cadenceSpm < CADENCE_BRISK_MAX -> "brisk"
        else -> "running"
    }

    fun regularityFor(stepCount: Int, cv: Double?): String = when {
        stepCount < MIN_STEPS_FOR_VERDICT -> "unknown"
        cv == null || cv.isNaN() || cv.isInfinite() -> "unknown"
        cv <= CV_REGULAR -> "regular"
        cv <= CV_IRREGULAR -> "somewhat_irregular"
        else -> "irregular"
    }

    /* ------------------------------ 文本 -------------------------------- */

    fun verdictText(verdict: String, cadenceSpm: Double?, stepCount: Int): String {
        val cadText = if (cadenceSpm == null) {
            "平均步频未知（单位步/分）"
        } else {
            "平均步频 ${round1(cadenceSpm)} 步/分"
        }
        return when (verdict) {
            "stationary" -> "几乎静止，未检测到步伐（加速度模长波动很小）"
            "no_steps" -> "有运动但未检测到清晰步伐（可能是非步行运动或手机晃动）"
            "insufficient_steps" -> "只检测到 ${stepCount} 步（不足 6 步），无法给出步频判定"
            "irregular" -> "步频节律不规整（相邻步间隔波动过大，intervalCv 超过 0.35）"
            "slow" -> "$cadText，属于慢走"
            "walking" -> "$cadText，属于常速步行"
            "brisk" -> "$cadText，属于快走"
            "running" -> "$cadText，属于跑步"
            else -> "未知"
        }
    }

    fun regularityText(regularity: String): String = when (regularity) {
        "regular" -> "节律规整（相邻步间隔稳定）"
        "somewhat_irregular" -> "节律略不规整（相邻步间隔有一定波动）"
        "irregular" -> "节律不规整（相邻步间隔波动很大）"
        "unknown" -> "无法判断节律（步数不足 6 步）"
        else -> "无法判断节律"
    }

    fun guide(verdict: String, regularity: String): String {
        val base = when (verdict) {
            "stationary", "no_steps" -> "请手持手机或放在裤袋里，连续走 10 秒左右再测"
            "insufficient_steps" -> "请多走几步并保持连续，尽量走满 10 秒再测"
            "irregular" -> "中途不要停顿、保持匀速行走；看手机或变速都会让节律变差"
            else -> "手机放置位置会影响振幅（手持/裤袋/背包），可换个位置复测"
        }
        return "$base；${regularityText(regularity)}"
    }

    fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0

    fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0

    val LIMITS: List<String> = listOf(
        "只用加速度计模长做峰值检测，不识别左右脚，也不做医学步态分析（不能判断跛行、平衡问题）。",
        "平均步频按首末步时间跨度计算，中途停顿或变速会被平均，并抬高相邻步间隔的 intervalCv。",
        "手机放置位置（手持/裤袋/背包）与走路姿势会影响振幅和检出率，可能漏计或误计步伐。",
        "未与系统计步器或专用设备对拍，不保证计步或步频精度。",
        "震动、晃动、骑行、坐车颠簸等非步行运动可能被误判为步伐，未检出步伐不能当作「没走路」的证据。",
        "不估算步幅、距离、卡路里，不推断身份或健康状况。",
        "仅用于趣味/粗测，不作医疗、运动训练或安全依据。",
    )
}
