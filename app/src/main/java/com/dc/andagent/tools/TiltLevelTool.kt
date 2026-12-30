package com.dc.andagent.tools

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 电子水平仪与磁力计金属扰动探测（只读传感器、零权限）。
 *
 * 只读：不改传感器配置、不申请权限、不联网、不落文件、不发通知；
 * 仅把磁力计基线写入本机 KV tilt_level/magnet_baseline。
 */
class TiltLevelTool(private val context: Context) : Tool {
    override val name = "tilt_level"
    override val description = "电子水平仪与磁力计金属扰动探测（只读传感器、零权限）：action=status（默认）读取当前加速度计/磁力计片刻读数，输出 tiltDeg（机身 +Z 屏幕法线与竖直向上方向的夹角，0=屏朝上水平，180=屏朝下水平）、pitchDeg/rollDeg（+Y/+X 轴相对水平面的仰角，正值为该侧抬高）、lowSideDeg（重力在机身 XY 平面投影的方位角，指向较低一侧，0=+X 右侧低、90=+Y 顶部低，水平或完全倒置时为 null）、levelState（tiltDeg <= tolerance_deg 为 level，否则 tilted）、magneticFieldUt（磁场总量 µT，无磁力计或读数时为 null）、baseline（KV tilt_level/magnet_baseline 已存基线，无则 null）、metal（有基线与磁力计读数时的 deltaUt/deltaPct/disturbed/thresholdPct，否则 null）、guide 与 limits；status 最多等待 1500ms 取加速度计与（若存在的）磁力计首个有效读数，无有效加速度计读数报错。action=measure 在 duration_ms 窗口内按 sample_ms 评估（默认 duration_ms=3000、sample_ms=100），用当时缓存的最新读数统计 tiltSamples、minTiltDeg/maxTiltDeg/meanTiltDeg/stdTiltDeg（总体标准差）、meanPitchDeg/meanRollDeg、levelSamples/levelRatio、magSamples、minFieldUt/maxFieldUt/meanFieldUt，并在有基线时给出 metal（peakDeltaPct/peakDeltaUt 取 |deltaPct| 最大的样本、disturbedSamples、disturbed、thresholdPct），返回 ticks、windowMs、sampleMs、当前参数与 guide/limits；窗口内无有效加速度计样本报错。action=calibrate 读取磁力计当前磁场总量并写入 KV 基线（未舍入原值 + calibratedAtMs），成功返回 baseline 与 channel；action=clear 删除该基线并返回 cleared。判定口径：level/tilted 与金属扰动都用未舍入原值，角度输出保留 1 位小数、磁场保留 2 位小数；|a| < 1.0 m/s² 的加速度样本与 <= 0 的磁场读数被忽略。写入范围仅本机 KV tilt_level 命名空间，不联网、不落文件、不发通知、不自动执行动作。局限：加速度计叠加运动加速度、磁力计受铁磁物体/握持姿态/扬声器影响，金属扰动不能区分金属种类或换算距离，仅供玩机与个人参考。"
    override val parameters = schemaOf(
        "action" to strParam("action：status（默认）读当前倾角/水平与磁场 | measure 窗口内采样统计（倾角极值/均值/标准差、磁场与金属扰动） | calibrate 把当前磁场总量存为基线 | clear 删除已存基线"),
        "duration_ms" to intParam("measure 可选：采样窗口毫秒，默认 3000，范围 1000-30000"),
        "sample_ms" to intParam("measure 可选：评估间隔毫秒，默认 100，范围 50-1000"),
        "tolerance_deg" to numParam("status/measure 可选：判为水平（level）的倾角上限（度），tiltDeg <= tolerance_deg 记 level，默认 1.0，范围 0.1-15"),
        "metal_threshold_pct" to numParam("status/measure 可选：金属扰动阈值（相对基线偏移百分比），|deltaPct| >= 该值记为 disturbed，默认 15，范围 1-100"),
    )

    override suspend fun execute(args: JsonObject): String = try {
        executeInner(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "ERROR: ${e.message ?: e.javaClass.simpleName}"
    }

    private suspend fun executeInner(args: JsonObject): String {
        val parsed = TiltLevelRules.parseArgs(
            args["action"],
            args["duration_ms"],
            args["sample_ms"],
            args["tolerance_deg"],
            args["metal_threshold_pct"],
        )
        if (parsed.error != null) return parsed.error

        if (parsed.action == TiltLevelRules.ACTION_CLEAR) return clearAction()

        val sm = context.getSystemService(SensorManager::class.java)
            ?: return "ERROR: 传感器服务不可用"

        if (parsed.action == TiltLevelRules.ACTION_CALIBRATE) {
            val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
                ?: return "ERROR: 设备没有磁力计，无法使用 calibrate"
            return calibrateAction(sm, mag)
        }

        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return "ERROR: 设备没有加速度计，无法使用 tilt_level"
        val mag = runCatching { sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) }.getOrNull()

        return when (parsed.action) {
            TiltLevelRules.ACTION_MEASURE -> measureAction(sm, accel, mag, parsed)
            else -> statusAction(sm, accel, mag, parsed)
        }
    }

    /* ------------------------------ status ------------------------------ */

    private sealed interface StatusOutcome {
        object RegisterFailed : StatusOutcome
        object Timeout : StatusOutcome
        data class Ok(val angles: TiltAngles, val magUt: Double?) : StatusOutcome
    }

    private suspend fun statusAction(
        sm: SensorManager,
        accel: Sensor,
        mag: Sensor?,
        parsed: TiltLevelArgs,
    ): String {
        val outcome = readStatusOnce(sm, accel, mag)
        val ok = when (outcome) {
            StatusOutcome.RegisterFailed -> return "ERROR: 无法注册加速度计监听"
            StatusOutcome.Timeout -> return "ERROR: 读取加速度计超时（1500ms 内没有数据）"
            is StatusOutcome.Ok -> outcome
        }
        val angles = ok.angles
        val magUt = ok.magUt
        val baseline = readBaseline()
        val levelState = TiltLevelRules.classifyTilt(angles.tiltDeg, parsed.toleranceDeg)
        val delta = if (baseline != null && magUt != null) {
            TiltLevelRules.metalDelta(magUt, baseline.baselineUt, parsed.metalThresholdPct)
        } else {
            null
        }
        return buildJsonObject {
            put("action", TiltLevelRules.ACTION_STATUS)
            put("accelerometerSensor", accel.name)
            if (mag == null) put("magnetometerSensor", JsonNull) else put("magnetometerSensor", mag.name)
            put("tiltDeg", TiltLevelRules.round1(angles.tiltDeg))
            put("pitchDeg", TiltLevelRules.round1(angles.pitchDeg))
            put("rollDeg", TiltLevelRules.round1(angles.rollDeg))
            val lowSide = angles.lowSideDeg
            if (lowSide == null) put("lowSideDeg", JsonNull)
            else put("lowSideDeg", TiltLevelRules.roundSide(lowSide))
            put("levelState", levelState)
            put("toleranceDeg", parsed.toleranceDeg)
            put("metalThresholdPct", parsed.metalThresholdPct)
            if (magUt == null) put("magneticFieldUt", JsonNull)
            else put("magneticFieldUt", TiltLevelRules.round2(magUt))
            if (baseline == null) {
                put("baseline", JsonNull)
            } else {
                putJsonObject("baseline") {
                    put("baselineUt", TiltLevelRules.round2(baseline.baselineUt))
                    put("calibratedAtMs", baseline.calibratedAtMs)
                }
            }
            if (delta == null) {
                put("metal", JsonNull)
            } else {
                putJsonObject("metal") {
                    put("deltaUt", TiltLevelRules.round2(delta.deltaUt))
                    put("deltaPct", TiltLevelRules.round1(delta.deltaPct))
                    put("disturbed", delta.disturbed)
                    put("thresholdPct", parsed.metalThresholdPct)
                }
            }
            put(
                "guide",
                TiltLevelRules.guideStatus(levelState, magUt != null, baseline != null, delta?.disturbed),
            )
            putTiltLimits()
        }.toString()
    }

    private suspend fun readStatusOnce(
        sm: SensorManager,
        accel: Sensor,
        mag: Sensor?,
    ): StatusOutcome = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        var angles: TiltAngles? = null
        var magUt: Double? = null
        var registerFailed = false
        var magRegisterFailed = false
        lateinit var finishRunnable: Runnable
        lateinit var finish: () -> Unit

        fun shouldFinish(): Boolean =
            angles != null && (mag == null || magRegisterFailed || magUt != null)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.size < 3) return
                when (event.sensor.type) {
                    Sensor.TYPE_ACCELEROMETER -> {
                        val computed = TiltLevelRules.computeTilt(
                            v[0].toDouble(), v[1].toDouble(), v[2].toDouble(),
                        )
                        if (computed != null) {
                            angles = computed
                            if (!done.get() && shouldFinish()) finish()
                        }
                    }
                    Sensor.TYPE_MAGNETIC_FIELD -> {
                        val field = TiltLevelRules.fieldMagnitude(
                            v[0].toDouble(), v[1].toDouble(), v[2].toDouble(),
                        )
                        if (field != null) {
                            magUt = field
                            if (!done.get() && shouldFinish()) finish()
                        }
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // 倾角与磁场读取不依赖精度回调。
            }
        }

        finish = {
            if (done.compareAndSet(false, true)) {
                handler.removeCallbacks(finishRunnable)
                runCatching { sm.unregisterListener(listener) }
                val a = angles
                val m = magUt
                val outcome = when {
                    registerFailed -> StatusOutcome.RegisterFailed
                    a == null -> StatusOutcome.Timeout
                    else -> StatusOutcome.Ok(a, m)
                }
                if (cont.isActive) cont.resume(outcome)
            }
        }

        finishRunnable = Runnable { finish() }

        handler.post {
            if (done.get()) return@post
            val registered = runCatching {
                sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI, handler)
            }.getOrDefault(false)
            if (!registered) {
                registerFailed = true
                finish()
                return@post
            }
            if (mag != null) {
                val magRegistered = runCatching {
                    sm.registerListener(listener, mag, SensorManager.SENSOR_DELAY_UI, handler)
                }.getOrDefault(false)
                if (!magRegistered) magRegisterFailed = true
            }
            if (shouldFinish()) {
                finish()
                return@post
            }
            if (!done.get()) handler.postDelayed(finishRunnable, STATUS_WAIT_MS)
        }
        cont.invokeOnCancellation {
            handler.post {
                if (done.compareAndSet(false, true)) {
                    handler.removeCallbacks(finishRunnable)
                    runCatching { sm.unregisterListener(listener) }
                }
            }
        }
    }

    /* ------------------------------ measure ----------------------------- */

    private sealed interface MeasureOutcome {
        object RegisterFailed : MeasureOutcome
        object NoData : MeasureOutcome
        data class Ok(val stats: TiltLevelRules.TiltStats) : MeasureOutcome
    }

    private suspend fun measureAction(
        sm: SensorManager,
        accel: Sensor,
        mag: Sensor?,
        parsed: TiltLevelArgs,
    ): String {
        val baseline = readBaseline()
        val outcome = collectMeasure(sm, accel, mag, parsed, baseline)
        val ok = when (outcome) {
            MeasureOutcome.RegisterFailed -> return "ERROR: 无法注册加速度计监听"
            MeasureOutcome.NoData -> return "ERROR: 读取加速度计超时（${parsed.durationMs}ms 内没有数据）"
            is MeasureOutcome.Ok -> outcome
        }
        val stats = ok.stats
        val peakPct = stats.peakMetalDeltaPct
        val peakUt = stats.peakMetalDeltaUt
        return buildJsonObject {
            put("action", TiltLevelRules.ACTION_MEASURE)
            put("accelerometerSensor", accel.name)
            if (mag == null) put("magnetometerSensor", JsonNull) else put("magnetometerSensor", mag.name)
            put("windowMs", parsed.durationMs)
            put("sampleMs", parsed.sampleMs)
            put("ticks", stats.ticks)
            put("tiltSamples", stats.tiltSamples)
            put("magSamples", stats.magSamples)
            putTiltNullableNumber("minTiltDeg", stats.minTiltDeg?.let { TiltLevelRules.round1(it) })
            putTiltNullableNumber("maxTiltDeg", stats.maxTiltDeg?.let { TiltLevelRules.round1(it) })
            putTiltNullableNumber("meanTiltDeg", stats.meanTiltDeg?.let { TiltLevelRules.round1(it) })
            putTiltNullableNumber("stdTiltDeg", stats.stdTiltDeg?.let { TiltLevelRules.round1(it) })
            putTiltNullableNumber("meanPitchDeg", stats.meanPitchDeg?.let { TiltLevelRules.round1(it) })
            putTiltNullableNumber("meanRollDeg", stats.meanRollDeg?.let { TiltLevelRules.round1(it) })
            put("levelSamples", stats.levelSamples)
            putTiltNullableNumber("levelRatio", stats.levelRatio?.let { TiltLevelRules.round3(it) })
            putTiltNullableNumber("minFieldUt", stats.minFieldUt?.let { TiltLevelRules.round2(it) })
            putTiltNullableNumber("maxFieldUt", stats.maxFieldUt?.let { TiltLevelRules.round2(it) })
            putTiltNullableNumber("meanFieldUt", stats.meanFieldUt?.let { TiltLevelRules.round2(it) })
            put("toleranceDeg", parsed.toleranceDeg)
            put("metalThresholdPct", parsed.metalThresholdPct)
            if (baseline != null && stats.magSamples > 0 && peakPct != null && peakUt != null) {
                putJsonObject("metal") {
                    put("baselineUt", TiltLevelRules.round2(baseline.baselineUt))
                    put("peakDeltaUt", TiltLevelRules.round2(peakUt))
                    put("peakDeltaPct", TiltLevelRules.round1(peakPct))
                    put("disturbed", stats.metalDisturbed == true)
                    put("disturbedSamples", stats.disturbedSamples)
                    put("thresholdPct", parsed.metalThresholdPct)
                }
            } else {
                put("metal", JsonNull)
            }
            put(
                "guide",
                TiltLevelRules.guideMeasure(stats.tiltSamples, stats.magSamples, stats.levelRatio, stats.metalDisturbed),
            )
            putTiltLimits()
        }.toString()
    }

    private suspend fun collectMeasure(
        sm: SensorManager,
        accel: Sensor,
        mag: Sensor?,
        parsed: TiltLevelArgs,
        baseline: BaselineInfo?,
    ): MeasureOutcome = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val stats = TiltLevelRules.TiltStats(parsed.toleranceDeg, baseline?.baselineUt, parsed.metalThresholdPct)
        var cachedAx: Double? = null
        var cachedAy: Double? = null
        var cachedAz: Double? = null
        var cachedMx: Double? = null
        var cachedMy: Double? = null
        var cachedMz: Double? = null
        val start = SystemClock.elapsedRealtime()
        val durationMs = parsed.durationMs.toLong()
        val deadline = start + durationMs
        var tickIndex = 0
        var registerFailed = false
        lateinit var tickRunnable: Runnable
        lateinit var deadlineRunnable: Runnable

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.size < 3) return
                when (event.sensor.type) {
                    Sensor.TYPE_ACCELEROMETER -> {
                        val ax = v[0].toDouble()
                        val ay = v[1].toDouble()
                        val az = v[2].toDouble()
                        if (TiltLevelRules.computeTilt(ax, ay, az) != null) {
                            cachedAx = ax
                            cachedAy = ay
                            cachedAz = az
                        }
                    }
                    Sensor.TYPE_MAGNETIC_FIELD -> {
                        val mx = v[0].toDouble()
                        val my = v[1].toDouble()
                        val mz = v[2].toDouble()
                        if (TiltLevelRules.fieldMagnitude(mx, my, mz) != null) {
                            cachedMx = mx
                            cachedMy = my
                            cachedMz = mz
                        }
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // 倾角与磁场读取不依赖精度回调。
            }
        }

        fun finish() {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacks(tickRunnable)
            handler.removeCallbacks(deadlineRunnable)
            runCatching { sm.unregisterListener(listener) }
            val outcome = when {
                registerFailed -> MeasureOutcome.RegisterFailed
                stats.tiltSamples == 0 -> MeasureOutcome.NoData
                else -> MeasureOutcome.Ok(stats)
            }
            if (cont.isActive) cont.resume(outcome)
        }

        fun evaluate() {
            stats.record(cachedAx, cachedAy, cachedAz, cachedMx, cachedMy, cachedMz)
        }

        tickRunnable = Runnable {
            if (done.get()) return@Runnable
            val now = SystemClock.elapsedRealtime()
            evaluate()
            val nextOffset = (tickIndex + 1).toLong() * parsed.sampleMs
            tickIndex++
            if (now >= deadline) {
                finish()
            } else if (nextOffset <= durationMs) {
                handler.postDelayed(tickRunnable, (start + nextOffset - now).coerceAtLeast(0L))
            } else {
                handler.postDelayed(deadlineRunnable, (deadline - now).coerceAtLeast(0L))
            }
        }

        deadlineRunnable = Runnable {
            if (done.get()) return@Runnable
            evaluate()
            finish()
        }

        handler.post {
            if (done.get()) return@post
            val registered = runCatching {
                sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI, handler)
            }.getOrDefault(false)
            if (!registered) {
                registerFailed = true
                finish()
                return@post
            }
            if (mag != null) {
                runCatching {
                    sm.registerListener(listener, mag, SensorManager.SENSOR_DELAY_UI, handler)
                }
            }
            if (!done.get()) handler.post(tickRunnable)
        }
        cont.invokeOnCancellation {
            handler.post {
                if (done.compareAndSet(false, true)) {
                    handler.removeCallbacks(tickRunnable)
                    handler.removeCallbacks(deadlineRunnable)
                    runCatching { sm.unregisterListener(listener) }
                }
            }
        }
    }

    /* ----------------------------- calibrate ---------------------------- */

    private sealed interface MagOutcome {
        object RegisterFailed : MagOutcome
        object Timeout : MagOutcome
        data class Ok(val magUt: Double) : MagOutcome
    }

    private suspend fun calibrateAction(sm: SensorManager, mag: Sensor): String {
        val outcome = readFirstMag(sm, mag)
        val magUt = when (outcome) {
            MagOutcome.RegisterFailed -> return "ERROR: 无法注册磁力计监听"
            MagOutcome.Timeout -> return "ERROR: 读取磁力计超时（1500ms 内没有数据）"
            is MagOutcome.Ok -> outcome.magUt
        }
        val nowMs = System.currentTimeMillis()
        try {
            KvStore(context).set(
                TiltLevelRules.KV_NAMESPACE,
                TiltLevelRules.KV_KEY_BASELINE,
                TiltLevelRules.encodeBaseline(magUt, nowMs),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return "ERROR: 保存磁力计基线失败"
        }
        return buildJsonObject {
            put("action", TiltLevelRules.ACTION_CALIBRATE)
            put("magnetometerSensor", mag.name)
            putJsonObject("baseline") {
                put("baselineUt", TiltLevelRules.round2(magUt))
                put("calibratedAtMs", nowMs)
            }
            putChannel()
            put("guide", TiltLevelRules.guideCalibrate(magUt))
            putTiltLimits()
        }.toString()
    }

    private suspend fun readFirstMag(sm: SensorManager, mag: Sensor): MagOutcome =
        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            val done = AtomicBoolean(false)
            var magUt: Double? = null
            var registerFailed = false
            lateinit var finishRunnable: Runnable
            lateinit var finish: () -> Unit

            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val v = event.values
                    if (v.size < 3) return
                    if (event.sensor.type != Sensor.TYPE_MAGNETIC_FIELD) return
                    val field = TiltLevelRules.fieldMagnitude(
                        v[0].toDouble(), v[1].toDouble(), v[2].toDouble(),
                    )
                    if (field != null) {
                        magUt = field
                        if (!done.get()) finish()
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    // 磁力计读取不依赖精度回调。
                }
            }

            finish = {
                if (done.compareAndSet(false, true)) {
                    handler.removeCallbacks(finishRunnable)
                    runCatching { sm.unregisterListener(listener) }
                    val m = magUt
                    val outcome = when {
                        registerFailed -> MagOutcome.RegisterFailed
                        m == null -> MagOutcome.Timeout
                        else -> MagOutcome.Ok(m)
                    }
                    if (cont.isActive) cont.resume(outcome)
                }
            }

            finishRunnable = Runnable { finish() }

            handler.post {
                if (done.get()) return@post
                val registered = runCatching {
                    sm.registerListener(listener, mag, SensorManager.SENSOR_DELAY_UI, handler)
                }.getOrDefault(false)
                if (!registered) {
                    registerFailed = true
                    finish()
                    return@post
                }
                if (!done.get()) handler.postDelayed(finishRunnable, STATUS_WAIT_MS)
            }
            cont.invokeOnCancellation {
                handler.post {
                    if (done.compareAndSet(false, true)) {
                        handler.removeCallbacks(finishRunnable)
                        runCatching { sm.unregisterListener(listener) }
                    }
                }
            }
        }

    /* ------------------------------- clear ------------------------------ */

    private fun clearAction(): String {
        val cleared = try {
            KvStore(context).delete(TiltLevelRules.KV_NAMESPACE, TiltLevelRules.KV_KEY_BASELINE)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return "ERROR: 清除磁力计基线失败"
        }
        return buildJsonObject {
            put("action", TiltLevelRules.ACTION_CLEAR)
            put("cleared", cleared)
            put("baseline", JsonNull)
            putChannel()
            put("guide", TiltLevelRules.guideClear(cleared))
            putTiltLimits()
        }.toString()
    }

    /* ------------------------------ helpers ----------------------------- */

    private fun readBaseline(): BaselineInfo? = runCatching {
        KvStore(context).get(TiltLevelRules.KV_NAMESPACE, TiltLevelRules.KV_KEY_BASELINE)
    }.getOrNull()?.let { TiltLevelRules.decodeBaseline(it) }

    companion object {
        private const val STATUS_WAIT_MS = 1500L
    }
}

private fun JsonObjectBuilder.putTiltLimits() {
    putJsonArray("limits") { TiltLevelRules.limits().forEach { add(JsonPrimitive(it)) } }
}

private fun JsonObjectBuilder.putChannel() {
    putJsonObject("channel") {
        put("namespace", TiltLevelRules.KV_NAMESPACE)
        putJsonArray("keys") {
            add(JsonPrimitive(TiltLevelRules.KV_KEY_BASELINE))
        }
    }
}

private fun JsonObjectBuilder.putTiltNullableNumber(key: String, value: Double?) {
    if (value == null) put(key, JsonNull) else put(key, value)
}
