package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * R166：温度曲线规则（首末变化 / 最小二乘斜率 / 拟合优度 / 趋势判定）。
 * 纯 JVM：不依赖 Android，不抛异常，坏输入返回 null / error 字符串。
 */
data class TempSample(val tMs: Long, val celsius: Double)

data class TempArgs(val durationMs: Int, val intervalMs: Int, val source: String, val error: String?)

data class TempAnalysis(
    val readings: Int,
    val sampleCount: Int,
    val droppedSamples: Int,
    val spanMs: Long,
    val effectiveRateHz: Double?,
    val firstCelsius: Double,
    val lastCelsius: Double,
    val minCelsius: Double,
    val maxCelsius: Double,
    val meanCelsius: Double,
    val deltaCelsius: Double,
    val slopeCPerMin: Double,
    val r2: Double?,
    val linearity: String,
    val trendConsistencyPct: Double?,
    val maxStepC: Double,
    val halfDropMs: Long?,
    val verdict: String,
)

object TempCurveRules {
    const val DEFAULT_DURATION_MS = 60000
    val DURATION_MS_RANGE = 5000..600000
    const val DEFAULT_INTERVAL_MS = 1000
    val INTERVAL_MS_RANGE = 200..10000
    const val MIN_VALID_SAMPLES = 4
    const val MIN_SPAN_MS = 2000L
    const val VALID_MIN_CELSIUS = -40.0
    const val VALID_MAX_CELSIUS = 125.0
    const val STABLE_DELTA = 0.5
    const val SLOPE_THRESHOLD = 0.05
    const val LINEARITY_LINEAR_R2 = 0.8
    const val LINEARITY_MODERATE_R2 = 0.5

    /* ----------------------------- parseArgs ---------------------------- */

    private fun parseDuration(raw: JsonElement?): Int? {
        if (raw == null || raw is JsonNull) return DEFAULT_DURATION_MS
        val p = raw as? JsonPrimitive ?: return null
        if (p.isString) return null
        return p.content.toIntOrNull()
    }

    private fun parseInterval(raw: JsonElement?): Int? {
        if (raw == null || raw is JsonNull) return DEFAULT_INTERVAL_MS
        val p = raw as? JsonPrimitive ?: return null
        if (p.isString) return null
        return p.content.toIntOrNull()
    }

    private fun parseSource(raw: JsonElement?): String? {
        if (raw == null || raw is JsonNull) return "auto"
        val p = raw as? JsonPrimitive ?: return null
        if (!p.isString) return null
        val v = p.content
        return if (v == "auto" || v == "ambient" || v == "battery") v else null
    }

    private fun fail(error: String): TempArgs =
        TempArgs(DEFAULT_DURATION_MS, DEFAULT_INTERVAL_MS, "auto", error)

    fun parseArgs(
        durationMsRaw: JsonElement?,
        intervalMsRaw: JsonElement?,
        sourceRaw: JsonElement?,
    ): TempArgs {
        val durationMs = parseDuration(durationMsRaw)
        if (durationMs == null || durationMs !in DURATION_MS_RANGE) {
            return fail("ERROR: duration_ms 需为 5000-600000 的整数")
        }
        val intervalMs = parseInterval(intervalMsRaw)
        if (intervalMs == null || intervalMs !in INTERVAL_MS_RANGE) {
            return fail("ERROR: interval_ms 需为 200-10000 的整数")
        }
        if (intervalMs >= durationMs) {
            return fail("ERROR: interval_ms 必须小于 duration_ms")
        }
        val source = parseSource(sourceRaw)
            ?: return fail("ERROR: source 需为 auto、ambient 或 battery")
        return TempArgs(durationMs, intervalMs, source, null)
    }

    /* ------------------------------ analyze ----------------------------- */

    fun analyze(samples: List<TempSample>): TempAnalysis? {
        val readings = samples.size
        val ts = ArrayList<Long>(readings)
        val ys = ArrayList<Double>(readings)
        var lastT = Long.MIN_VALUE
        for (s in samples) {
            val c = s.celsius
            if (c.isNaN() || c.isInfinite()) continue
            if (c < VALID_MIN_CELSIUS || c > VALID_MAX_CELSIUS) continue
            if (ts.isNotEmpty() && s.tMs < lastT) continue
            ts.add(s.tMs)
            ys.add(c)
            lastT = s.tMs
        }
        val n = ts.size
        if (n < MIN_VALID_SAMPLES) return null
        val span = ts[n - 1] - ts[0]
        if (span < MIN_SPAN_MS) return null

        var minC = ys[0]
        var maxC = ys[0]
        var sumC = 0.0
        for (y in ys) {
            sumC += y
            if (y < minC) minC = y
            if (y > maxC) maxC = y
        }
        val meanC = sumC / n
        val first = ys[0]
        val last = ys[n - 1]
        val delta = last - first
        // 所有有效读数相等时（恒定序列）直接判定方差为零：避免浮点累加残差让 syy 变成极小正数，
        // 否则 r2 会被算成 0.0 并误判为 noisy。
        val allEqual = maxC == minC

        val t0 = ts[0]
        val xs = DoubleArray(n) { (ts[it] - t0) / 60000.0 }
        var sumX = 0.0
        var sumY = 0.0
        for (i in 0 until n) {
            sumX += xs[i]
            sumY += ys[i]
        }
        val xbar = sumX / n
        val ybar = sumY / n
        var sxx = 0.0
        var syy = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val dx = xs[i] - xbar
            val dy = ys[i] - ybar
            sxx += dx * dx
            syy += dy * dy
            sxy += dx * dy
        }
        if (sxx <= 0.0) return null
        val slope = if (allEqual) 0.0 else sxy / sxx
        val r2 = if (allEqual || syy <= 0.0) null else (sxy * sxy) / (sxx * syy)

        val trendConsistencyPct: Double? = if (delta == 0.0) null else {
            var consistent = 0
            for (i in 1 until n) {
                val ok = if (delta > 0.0) ys[i] >= ys[i - 1] else ys[i] <= ys[i - 1]
                if (ok) consistent++
            }
            consistent * 100.0 / (n - 1)
        }

        var maxStep = 0.0
        for (i in 1 until n) {
            val d = kotlin.math.abs(ys[i] - ys[i - 1])
            if (d > maxStep) maxStep = d
        }

        val halfDropMs: Long? = if (kotlin.math.abs(delta) < STABLE_DELTA) null else {
            val mid = first + delta / 2.0
            var found: Long? = null
            for (i in 1 until n) {
                val hit = if (delta < 0.0) ys[i] <= mid else ys[i] >= mid
                if (hit) {
                    found = ts[i] - ts[0]
                    break
                }
            }
            found
        }

        val effectiveRateHz = if (span <= 0L) null else (n - 1) * 1000.0 / span
        val linearity = linearityFor(r2)
        val verdict = verdictFor(delta, slope)

        return TempAnalysis(
            readings = readings,
            sampleCount = n,
            droppedSamples = readings - n,
            spanMs = span,
            effectiveRateHz = effectiveRateHz,
            firstCelsius = first,
            lastCelsius = last,
            minCelsius = minC,
            maxCelsius = maxC,
            meanCelsius = meanC,
            deltaCelsius = delta,
            slopeCPerMin = slope,
            r2 = r2,
            linearity = linearity,
            trendConsistencyPct = trendConsistencyPct,
            maxStepC = maxStep,
            halfDropMs = halfDropMs,
            verdict = verdict,
        )
    }

    /* ---------------------------- 分类与判定 ---------------------------- */

    fun linearityFor(r2: Double?): String = when {
        r2 == null || r2.isNaN() || r2.isInfinite() -> "unknown"
        r2 >= LINEARITY_LINEAR_R2 -> "linear"
        r2 >= LINEARITY_MODERATE_R2 -> "moderate"
        else -> "noisy"
    }

    fun verdictFor(delta: Double, slope: Double): String = when {
        kotlin.math.abs(delta) < STABLE_DELTA -> "stable"
        delta <= -STABLE_DELTA && slope <= -SLOPE_THRESHOLD -> "cooling"
        delta >= STABLE_DELTA && slope >= SLOPE_THRESHOLD -> "heating"
        else -> "fluctuating"
    }

    /* ------------------------------ 文本 -------------------------------- */

    fun verdictText(verdict: String, deltaCelsius: Double, slopeCPerMin: Double): String =
        when (verdict) {
            "stable" -> "读数基本稳定（首末变化 ${round2(deltaCelsius)}°C，低于 0.5°C 稳定阈值）"
            "cooling" -> "检测到降温趋势：首末变化 ${round2(deltaCelsius)}°C，线性速率 ${round2(slopeCPerMin)} °C/分"
            "heating" -> "检测到升温趋势：首末变化 ${round2(deltaCelsius)}°C，线性速率 ${round2(slopeCPerMin)} °C/分"
            "fluctuating" -> "读数有波动但没有稳定趋势：首末变化 ${round2(deltaCelsius)}°C，线性速率 ${round2(slopeCPerMin)} °C/分"
            else -> "未知"
        }

    fun sourceNote(source: String): String = when (source) {
        "ambient" -> "使用环境温度传感器读数（比电池温度更接近空气温度，但仍受机身发热影响）"
        "battery" -> "使用电池温度读数：电池温度不等于空气温度，且手机自身发热会掩盖环境变化"
        else -> ""
    }

    fun guide(verdict: String, source: String): String {
        val base = when (verdict) {
            "stable" -> "读数变化不明显：看降温/升温曲线请把手机放进目标环境后持续更久（如 2-5 分钟）再测；电池温度变化慢，短窗口可能看不出趋势"
            "cooling", "heating" -> "把手机放在目标环境中保持不动、别充电别亮屏，趋势会更清晰"
            "fluctuating" -> "读数抖动多：避免边充电边测、避免手持（手温会加热手机），并适当加大采样间隔"
            else -> "读数变化不明显：看降温/升温曲线请把手机放进目标环境后持续更久（如 2-5 分钟）再测；电池温度变化慢，短窗口可能看不出趋势"
        }
        return if (source == "battery") {
            base + "；当前为电池温度（不是空气温度），手机发热会掩盖环境变化"
        } else {
            base
        }
    }

    fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0

    fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0

    val LIMITS: List<String> = listOf(
        "多数手机没有环境温度传感器，此时只能回落到电池温度；电池温度是电池自身温度，不等于空气温度，手机芯片与充电发热会掩盖环境变化。",
        "电池温度从系统电池状态广播读取，分辨率约 0.1°C 且系统更新较慢；按 interval_ms 轮询可能重复读到同一值，短窗口看不出变化。",
        "线性回归只是经验拟合，真实降温/升温曲线多接近指数规律，结果不外推到窗口之外，也不预测未来温度。",
        "手机壳材质、摆放位置（冰箱内壁/桌面）以及是否充电、亮屏或运行任务都会影响读数。",
        "非有限值或超出 -40~125°C 的读数会被丢弃，并计入 droppedSamples。",
        "未与外部温度计校准，只适合趋势粗测（如观察冰箱降温、充电发热趋势）。",
        "不能用于食品安全、医疗、计量等严肃判断。",
    )
}
