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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * R165：加速度计步态检测（只读、零权限）：步数 / 步频 / 节律规整度。
 *
 * 只读：不写任何数据、不改传感器配置、不申请权限。
 */
class GaitTool(private val context: Context) : Tool {
    override val name = "gait_analyze"
    override val description = "步态检测（只读、零权限）：在 duration_ms 窗口内以 SENSOR_DELAY_GAME 采样加速度计，按加速度模长相对 ±400ms 局部均值（不含峰值自身）的超出量做峰值检测（超出 ≥0.5 m/s² 计一步；相邻步最小间隔 250ms，间隔内幅值（相对各自局部均值的超出量）更高的峰替换前一步；平台末样本须右邻严格更低、且平台最左端存在严格更低的左侧样本才算峰），返回步数 stepCount、平均步频 cadenceSpm（按首末步时间跨度计算，即 (步数-1)×60000/首末步跨度毫秒，不足 2 步为 null）、相邻步间隔统计 intervalMeanMs/intervalStdMs（总体标准差）/intervalCv（标准差/均值）/intervalMinMs/intervalMaxMs、每步幅值 amplitudeMean/amplitudeMax（m/s²）、窗口内加速度模长标准差 motionStd、节律 regularity（regular：步数≥6 且 intervalCv≤0.15 / somewhat_irregular：0.15<intervalCv≤0.35 / irregular：>0.35 / unknown：不足 6 步）与 verdict（stationary：未检出步伐且 motionStd<0.25 / no_steps：未检出步伐但有明显运动 / insufficient_steps：检出 1-5 步 / irregular：步数≥6 且 intervalCv>0.35 / slow：步频<80 步/分 / walking：80≤步频<130 / brisk：130≤步频<160 / running：≥160；slow/walking/brisk/running 仅在步数≥6 且节律未被判为 irregular 时按步频给出），以及 verdictText、guide 与诚实边界 limits。非有限值或模长不在 0.5-60 m/s² 的样本被跳过，时间戳早于上一有效样本的乱序样本被跳过。只读：不写任何数据、不改传感器配置、不申请权限。只用加速度计模长做峰值检测，不识别左右脚、不做医学步态分析；手机放置位置影响振幅与检出率；中途停顿会拉低平均步频并抬高 intervalCv；不估算步幅/距离/卡路里；震动/晃动/骑行可能被误判为步伐。"
    override val parameters = schemaOf(
        "duration_ms" to intParam("采样窗口毫秒，默认 10000，范围 3000-30000"),
    )

    override suspend fun execute(args: JsonObject): String = try {
        executeInner(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "ERROR: ${e.message ?: e.javaClass.simpleName}"
    }

    private suspend fun executeInner(args: JsonObject): String {
        val parsed = GaitRules.parseArgs(args["duration_ms"])
        if (parsed.error != null) return parsed.error
        val sm = context.getSystemService(SensorManager::class.java)
            ?: return "ERROR: 传感器服务不可用"
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return "ERROR: 设备没有加速度计，无法做步态检测"
        val samples = when (val outcome = collect(sm, sensor, parsed.durationMs)) {
            CollectOutcome.RegisterFailed -> return "ERROR: 无法注册加速度计监听（传感器不可用或被系统限制）"
            CollectOutcome.Empty -> return "ERROR: 读取加速度计超时（${parsed.durationMs}ms 内没有数据）"
            is CollectOutcome.Ok -> outcome.samples
        }
        val analysis = GaitRules.analyze(samples)
            ?: return "ERROR: 加速度读数异常或样本不足（${parsed.durationMs}ms 窗口内无法分析步态）"
        val verdictText = GaitRules.verdictText(analysis.verdict, analysis.cadenceSpm, analysis.stepCount)
        val guide = GaitRules.guide(analysis.verdict, analysis.regularity)
        return buildJsonObject {
            put("sensor", sensor.name)
            put("accelerationUnit", "m/s²")
            put("windowMs", parsed.durationMs)
            put("samples", analysis.sampleCount)
            put("sampledSpanMs", analysis.spanMs)
            val rate = analysis.effectiveRateHz
            if (rate == null) put("effectiveRateHz", JsonNull) else put("effectiveRateHz", GaitRules.round1(rate))
            put("stepCount", analysis.stepCount)
            val cadence = analysis.cadenceSpm
            if (cadence == null) put("cadenceSpm", JsonNull) else put("cadenceSpm", GaitRules.round1(cadence))
            val iMean = analysis.intervalMeanMs
            if (iMean == null) put("intervalMeanMs", JsonNull) else put("intervalMeanMs", GaitRules.round1(iMean))
            val iStd = analysis.intervalStdMs
            if (iStd == null) put("intervalStdMs", JsonNull) else put("intervalStdMs", GaitRules.round1(iStd))
            val iCv = analysis.intervalCv
            if (iCv == null) put("intervalCv", JsonNull) else put("intervalCv", GaitRules.round3(iCv))
            val iMin = analysis.intervalMinMs
            if (iMin == null) put("intervalMinMs", JsonNull) else put("intervalMinMs", iMin)
            val iMax = analysis.intervalMaxMs
            if (iMax == null) put("intervalMaxMs", JsonNull) else put("intervalMaxMs", iMax)
            val ampMean = analysis.amplitudeMean
            if (ampMean == null) put("amplitudeMean", JsonNull) else put("amplitudeMean", GaitRules.round2(ampMean))
            val ampMax = analysis.amplitudeMax
            if (ampMax == null) put("amplitudeMax", JsonNull) else put("amplitudeMax", GaitRules.round2(ampMax))
            put("motionStd", GaitRules.round2(analysis.motionStd))
            put("regularity", analysis.regularity)
            put("verdict", analysis.verdict)
            put("verdictText", verdictText)
            put("guide", guide)
            putJsonArray("limits") { GaitRules.LIMITS.forEach { add(JsonPrimitive(it)) } }
        }.toString()
    }

    /* ------------------------------- sampler ----------------------------- */

    private sealed interface CollectOutcome {
        data class Ok(val samples: List<GaitSample>) : CollectOutcome
        object Empty : CollectOutcome
        object RegisterFailed : CollectOutcome
    }

    private suspend fun collect(
        sm: SensorManager,
        sensor: Sensor,
        windowMs: Int,
    ): CollectOutcome = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val samples = ArrayList<GaitSample>()

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.size < 3) return
                samples.add(
                    GaitSample(
                        event.timestamp / 1_000_000L,
                        v[0].toDouble(),
                        v[1].toDouble(),
                        v[2].toDouble(),
                    ),
                )
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // 步态检测不依赖精度回调。
            }
        }

        lateinit var finishRunnable: Runnable

        var registerFailed = false

        fun finish() {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacks(finishRunnable)
            runCatching { sm.unregisterListener(listener) }
            val outcome: CollectOutcome = when {
                registerFailed -> CollectOutcome.RegisterFailed
                samples.isEmpty() -> CollectOutcome.Empty
                else -> CollectOutcome.Ok(samples.toList())
            }
            if (cont.isActive) cont.resume(outcome)
        }

        finishRunnable = Runnable { finish() }

        val registered = runCatching {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
        }.getOrDefault(false)
        if (!registered) {
            registerFailed = true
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
