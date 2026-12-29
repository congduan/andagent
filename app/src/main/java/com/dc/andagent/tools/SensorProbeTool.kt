package com.dc.andagent.tools

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * R164：传感器组合探测（只读、零权限）：加速度计简易水平仪 + 磁力计铁磁扰动探测。
 *
 * 只读：不写任何数据、不改传感器配置、不申请权限。
 */
class SensorProbeTool(private val context: Context) : Tool {
    override val name = "sensor_probe"
    override val description = "传感器组合探测（只读、零权限）：用手机内置加速度计与磁力计做简易水平仪与铁磁扰动探测。action=level（默认）在 window_ms 窗口内采样加速度计重力向量，对窗口内样本取平均后返回 rollDeg/pitchDeg/tiltDeg（重力方向与屏幕 +z 轴夹角，平放朝上为 0°）、gMagnitude、气泡偏移 bubbleX/bubbleY（-1..1）、窗口内倾斜抖动 noiseDeg（窗口内样本重力方向两两之间的最大夹角，单位度；同倾角反向摆动也算抖动）、stable（noiseDeg≤0.5、重力模长合理且窗口内没有越界样本）与 verdict（very_level/level/slight/tilted/unstable；重力模长不在地球重力范围，或窗口内出现非有限值/模长超出 0.5-60 m/s² 的样本时为 implausible，此时不给出水平结论、noiseDeg 记 0）；action=metal 先在 baseline_ms 窗口建立地磁基线，再在 duration_ms 窗口以磁力计采样与基线比较，返回 baselineMagUt、currentMeanMagUt（探测窗口样本平均向量的模长，不是逐样本模长平均值）、峰值矢量差 peakDeltaVecUt（µT）、峰值模长差 peakDeltaMagUt、超阈值样本数 exceedSamples、首末超阈值样本时间差 exceedSpanMs（不足 2 个超阈值样本时为 0）、磁力计精度 accuracy（unreliable/low/medium/high，未收到精度回调时为 unknown）与 verdict（none：峰值<阈值 / weak：阈值≤峰值<3×阈值 / strong：峰值≥3×阈值），以及排查建议 guide 与诚实边界 limits。只读：不写任何数据、不改传感器配置、不申请权限。未做校准，灵敏度远低于专业金属探测仪，仅用于趣味/粗测（桌面是否水平、铁磁物体是否靠近），不能识别金属种类或测距。"
    override val parameters = schemaOf(
        "action" to strParam("level（默认）水平仪 | metal 磁力计铁磁扰动探测"),
        "window_ms" to intParam("level 可选：采样窗口毫秒，默认 600，范围 100-3000；仅 action=level"),
        "baseline_ms" to intParam("metal 可选：基线采样窗口毫秒，默认 1500，范围 500-5000；仅 action=metal"),
        "duration_ms" to intParam("metal 可选：探测采样窗口毫秒，默认 3000，范围 500-15000；仅 action=metal"),
        "threshold_ut" to numParam("metal 可选：矢量差报警阈值（µT），默认 8.0，范围 0.5-100.0；仅 action=metal"),
    )

    override suspend fun execute(args: JsonObject): String = try {
        executeInner(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "ERROR: ${e.message ?: e.javaClass.simpleName}"
    }

    private suspend fun executeInner(args: JsonObject): String {
        val parsed = SensorProbeRules.parseArgs(
            args["action"],
            args["window_ms"],
            args["baseline_ms"],
            args["duration_ms"],
            args["threshold_ut"],
        )
        if (parsed.error != null) return parsed.error
        val sm = context.getSystemService(SensorManager::class.java)
            ?: return "ERROR: 传感器服务不可用"
        return when (parsed.action) {
            "level" -> levelAction(sm, parsed)
            else -> metalAction(sm, parsed)
        }
    }

    /* ------------------------------- level ------------------------------- */

    private suspend fun levelAction(sm: SensorManager, parsed: ProbeArgs): String {
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return "ERROR: 设备没有加速度计，无法使用水平仪"
        val collected = collect(sm, sensor, parsed.windowMs, SensorManager.SENSOR_DELAY_UI)
            ?: return "ERROR: 读取加速度计超时（${parsed.windowMs}ms 内没有数据）"
        val vectors = collected.readings.map { it.values }
        val mean = SensorProbeRules.meanVector(vectors)
            ?: return "ERROR: 加速度读数异常（窗口内没有有效样本）"
        val m = SensorProbeRules.magnitude(mean)
        val tilt = SensorProbeRules.tiltFromGravity(mean[0], mean[1], mean[2])
            ?: return "ERROR: 加速度读数异常（重力模长 ${SensorProbeRules.round2(m)} m/s² 不在地球重力常见范围）"
        // 任一非有限/模长越界的样本都会让整窗不可信（返回 null）：此时不报抖动数值，直接判 implausible。
        val spread = SensorProbeRules.directionSpreadDeg(vectors)
        val windowAnomalous = spread == null
        val gPlausible = SensorProbeRules.gravityPlausible(tilt.gMagnitude)
        val noiseDeg = SensorProbeRules.levelNoiseDeg(spread, gPlausible)
        val stable = SensorProbeRules.isStable(noiseDeg, gPlausible, windowAnomalous)
        val verdict = SensorProbeRules.levelVerdict(tilt.tiltDeg, noiseDeg, gPlausible, windowAnomalous)
        val verdictText = SensorProbeRules.levelVerdictText(verdict)
        val guide = SensorProbeRules.levelGuide(verdict)
        return buildJsonObject {
            put("action", "level")
            put("sensor", sensor.name)
            put("unit", "m/s²")
            put("angleUnit", "deg")
            put("tiltDeg", SensorProbeRules.round2(tilt.tiltDeg))
            put("rollDeg", SensorProbeRules.round2(tilt.rollDeg))
            put("pitchDeg", SensorProbeRules.round2(tilt.pitchDeg))
            put("gMagnitude", SensorProbeRules.round2(tilt.gMagnitude))
            put("bubbleX", SensorProbeRules.round2(tilt.bubbleX))
            put("bubbleY", SensorProbeRules.round2(tilt.bubbleY))
            put("samples", collected.readings.size)
            put("windowMs", parsed.windowMs)
            put("noiseDeg", SensorProbeRules.round2(noiseDeg))
            put("stable", stable)
            put("gravityPlausible", gPlausible)
            put("verdict", verdict)
            put("verdictText", verdictText)
            put("guide", guide)
            putJsonArray("limits") { SensorProbeRules.LIMITS.forEach { add(JsonPrimitive(it)) } }
        }.toString()
    }

    /* ------------------------------- metal ------------------------------- */

    private suspend fun metalAction(sm: SensorManager, parsed: ProbeArgs): String {
        val sensor = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            ?: return "ERROR: 设备没有磁力计，无法做铁磁扰动探测"
        val baselineCollected = collect(sm, sensor, parsed.baselineMs, SensorManager.SENSOR_DELAY_GAME)
            ?: return "ERROR: 读取磁力计超时（${parsed.baselineMs}ms 内没有数据）"
        val baselineMean = SensorProbeRules.meanVector(baselineCollected.readings.map { it.values })
            ?: return "ERROR: 读取磁力计基线失败"
        val baselineMag = SensorProbeRules.magnitude(baselineMean)
        if (baselineMag < SensorProbeRules.MIN_BASELINE_UT) {
            return "ERROR: 磁力计基线场强异常（${SensorProbeRules.round2(baselineMag)} µT），请先做 8 字校准并远离磁体后重试"
        }
        val probeCollected = collect(
            sm,
            sensor,
            parsed.durationMs,
            SensorManager.SENSOR_DELAY_GAME,
            baselineCollected.accuracy,
        ) ?: return "ERROR: 读取磁力计超时（${parsed.durationMs}ms 内没有数据）"
        val metalSamples = probeCollected.readings.map {
            MetalSample(it.tMs, it.values[0], it.values[1], it.values[2])
        }
        val analysis = SensorProbeRules.analyzeMetal(baselineMean, metalSamples, parsed.thresholdUt)
            ?: return "ERROR: 磁力计探测样本不足"
        val accuracyCode = probeCollected.accuracy
        val accuracy = SensorProbeRules.accuracyLabel(accuracyCode)
        val fieldPlausible = SensorProbeRules.metalFieldPlausible(analysis.baselineMagUt)
        val fieldNote = SensorProbeRules.metalFieldNote(analysis.baselineMagUt, fieldPlausible)
        val verdictText = SensorProbeRules.metalVerdictText(analysis.verdict)
        val guide = SensorProbeRules.metalGuide(
            analysis.verdict,
            accuracy,
            fieldPlausible,
        )
        return buildJsonObject {
            put("action", "metal")
            put("sensor", sensor.name)
            put("unit", "µT")
            put("baselineMagUt", SensorProbeRules.round2(analysis.baselineMagUt))
            putJsonObject("baselineVec") {
                put("x", SensorProbeRules.round2(analysis.baselineVec[0]))
                put("y", SensorProbeRules.round2(analysis.baselineVec[1]))
                put("z", SensorProbeRules.round2(analysis.baselineVec[2]))
            }
            put("currentMeanMagUt", SensorProbeRules.round2(analysis.currentMeanMagUt))
            put("peakDeltaVecUt", SensorProbeRules.round2(analysis.peakDeltaVecUt))
            put("peakDeltaMagUt", SensorProbeRules.round2(analysis.peakDeltaMagUt))
            put("thresholdUt", SensorProbeRules.round2(parsed.thresholdUt))
            put("baselineSamples", baselineCollected.readings.size)
            put("samples", analysis.sampleCount)
            put("exceedSamples", analysis.exceedSamples)
            put("exceedSpanMs", analysis.exceedSpanMs)
            put("accuracyCode", accuracyCode)
            put("accuracy", accuracy)
            put("fieldPlausible", fieldPlausible)
            put("fieldNote", fieldNote)
            put("verdict", analysis.verdict)
            put("verdictText", verdictText)
            put("guide", guide)
            putJsonArray("limits") { SensorProbeRules.LIMITS.forEach { add(JsonPrimitive(it)) } }
        }.toString()
    }

    /* ------------------------------- sampler ----------------------------- */

    private data class Reading(val tMs: Long, val values: DoubleArray)

    private data class Collected(val readings: List<Reading>, val accuracy: Int)

    private suspend fun collect(
        sm: SensorManager,
        sensor: Sensor,
        windowMs: Int,
        rate: Int,
        initialAccuracy: Int = -1,
    ): Collected? = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val readings = ArrayList<Reading>()
        var lastAccuracy = initialAccuracy

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.size < 3) return
                readings.add(
                    Reading(
                        event.timestamp / 1_000_000L,
                        doubleArrayOf(v[0].toDouble(), v[1].toDouble(), v[2].toDouble()),
                    ),
                )
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                lastAccuracy = accuracy
            }
        }

        lateinit var finishRunnable: Runnable

        fun finish() {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacks(finishRunnable)
            runCatching { sm.unregisterListener(listener) }
            val result = if (readings.isEmpty()) {
                null
            } else {
                Collected(readings.toList(), lastAccuracy)
            }
            if (cont.isActive) cont.resume(result)
        }

        finishRunnable = Runnable { finish() }

        val registered = runCatching {
            sm.registerListener(listener, sensor, rate, handler)
        }.getOrDefault(false)
        if (!registered) {
            finish()
            return@suspendCancellableCoroutine
        }
        handler.postDelayed(finishRunnable, windowMs.toLong())
        cont.invokeOnCancellation {
            handler.removeCallbacks(finishRunnable)
            if (done.compareAndSet(false, true)) {
                runCatching { sm.unregisterListener(listener) }
            }
        }
    }
}
