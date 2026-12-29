package com.dc.andagent.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.atomic.AtomicReference

/**
 * R166：温度曲线测量（只读、零权限）：首末变化 / 最小二乘斜率 / 拟合优度 / 趋势判定。
 *
 * 只读：不写任何数据、不改传感器配置、不申请权限。
 */
class TempCurveTool(private val context: Context) : Tool {
    override val name = "temp_curve"
    override val description = "温度曲线测量（只读、零权限）：在 duration_ms 窗口内每 interval_ms 读取一次温度，做温度随时间的趋势分析。温度来源 source：auto（默认，设备有环境温度传感器 TYPE_AMBIENT_TEMPERATURE 就用它，否则用电池温度）/ ambient（只用环境温度传感器）/ battery（电池温度，从系统电池状态广播读取，分辨率 0.1°C）。返回实际使用的 source、读数条数 readings、有效样本数 samples（丢弃非有限值、超出 -40~125°C 或时间戳早于上一有效样本的读数）、droppedSamples、采样跨度 sampledSpanMs、有效采样率 effectiveRateHz、首末读数 firstCelsius/lastCelsius、最小/最大/均值 minCelsius/maxCelsius/meanCelsius、总变化 deltaCelsius（末-首）、最小二乘线性斜率 slopeCPerMin（°C/分）、拟合优度 r2（读数方差为 0 时为 null）、线性度 linearity（linear：r2≥0.8 / moderate：0.5≤r2<0.8 / noisy：r2<0.5 / unknown：r2 为 null）、趋势一致度 trendConsistencyPct（相邻样本沿 delta 方向变化的步数占比，相等视为一致，delta 为 0 时为 null）、最大相邻跳变 maxStepC、半程时间 halfDropMs（首个达到或越过首末中点值的样本相对首样本的时间差，|deltaCelsius|<0.5 时为 null）、verdict（stable：|deltaCelsius|<0.5 / cooling：deltaCelsius≤-0.5 且斜率≤-0.05°C/分 / heating：deltaCelsius≥0.5 且斜率≥0.05°C/分 / fluctuating：其余）以及 verdictText、sourceNote、guide 与诚实边界 limits。有效样本不足 4 条或跨度不足 2000ms 时报错不生成 JSON。只读：不写任何数据、不改传感器配置、不申请权限。多数手机没有环境温度传感器，回落电池温度时读的是电池温度而非空气温度，受手机自身发热与热惯性影响，变化缓慢；线性斜率只是经验拟合，不外推到窗口之外；未与外部温度计校准，仅适合趋势粗测（如冰箱降温、充电发热趋势），不能用于食品安全/医疗/计量等严肃判断。"
    override val parameters = schemaOf(
        "duration_ms" to intParam("采样窗口毫秒，默认 60000，范围 5000-600000"),
        "interval_ms" to intParam("采样间隔毫秒，默认 1000，范围 200-10000，且必须小于 duration_ms"),
        "source" to strParam("温度来源：auto（默认）有环境温度传感器就用，否则用电池温度 | ambient 环境温度传感器 | battery 电池温度"),
    )

    override suspend fun execute(args: JsonObject): String = try {
        executeInner(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "ERROR: ${e.message ?: e.javaClass.simpleName}"
    }

    private suspend fun executeInner(args: JsonObject): String {
        val parsed = TempCurveRules.parseArgs(args["duration_ms"], args["interval_ms"], args["source"])
        if (parsed.error != null) return parsed.error

        val requestedSource = parsed.source
        var sm: SensorManager? = null
        var ambientSensor: Sensor? = null
        if (requestedSource == "ambient" || requestedSource == "auto") {
            sm = context.getSystemService(SensorManager::class.java)
            if (requestedSource == "ambient" && sm == null) {
                return "ERROR: 传感器服务不可用"
            }
            ambientSensor = sm?.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)
            if (requestedSource == "ambient" && ambientSensor == null) {
                return "ERROR: 设备没有环境温度传感器，可改用 source=auto 或 battery 读取电池温度"
            }
        }
        val actualSource = if (requestedSource == "auto") {
            if (ambientSensor != null) "ambient" else "battery"
        } else {
            requestedSource
        }

        val durationMs = parsed.durationMs
        val intervalMs = parsed.intervalMs
        val samples = ArrayList<TempSample>()
        val start = SystemClock.elapsedRealtime()
        val ticks = durationMs / intervalMs

        if (actualSource == "ambient") {
            val manager = sm!!
            val sensor = ambientSensor!!
            val handler = Handler(Looper.getMainLooper())
            val latest = AtomicReference<Double?>(null)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val v = event.values
                    if (v.isNotEmpty()) latest.set(v[0].toDouble())
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    // 温度曲线不依赖精度回调。
                }
            }
            val registered = runCatching {
                manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI, handler)
            }.getOrDefault(false)
            if (!registered) {
                return "ERROR: 无法注册环境温度传感器监听（传感器不可用或被系统限制）"
            }
            try {
                for (i in 0..ticks) {
                    val target = start + i.toLong() * intervalMs
                    val wait = target - SystemClock.elapsedRealtime()
                    if (wait > 0) delay(wait)
                    val t = SystemClock.elapsedRealtime() - start
                    val v = latest.get()
                    if (v != null) samples.add(TempSample(t, v))
                }
            } finally {
                runCatching { manager.unregisterListener(listener) }
            }
        } else {
            for (i in 0..ticks) {
                val target = start + i.toLong() * intervalMs
                val wait = target - SystemClock.elapsedRealtime()
                if (wait > 0) delay(wait)
                val t = SystemClock.elapsedRealtime() - start
                val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (sticky == null) {
                    if (i == 0) return "ERROR: 读取电池温度失败（系统未返回电池状态广播）"
                    continue
                }
                if (!sticky.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) {
                    if (i == 0) return "ERROR: 电池状态广播不含温度字段（EXTRA_TEMPERATURE）"
                    continue
                }
                val raw = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (raw == Int.MIN_VALUE) {
                    if (i == 0) return "ERROR: 电池状态广播不含温度字段（EXTRA_TEMPERATURE）"
                    continue
                }
                samples.add(TempSample(t, raw / 10.0))
            }
        }

        if (samples.isEmpty()) {
            return if (actualSource == "ambient") {
                "ERROR: 读取环境温度超时（${durationMs}ms 内没有数据）"
            } else {
                "ERROR: 读取电池温度失败（${durationMs}ms 内没有读数）"
            }
        }

        val analysis = TempCurveRules.analyze(samples)
            ?: return "ERROR: 温度读数异常或样本不足（需 ≥4 个有效读数且跨度 ≥2000ms，${durationMs}ms 窗口内无法分析温度趋势）"

        val sensorName = if (actualSource == "ambient") ambientSensor?.name ?: "ambient" else "battery"
        val verdictText = TempCurveRules.verdictText(analysis.verdict, analysis.deltaCelsius, analysis.slopeCPerMin)
        val sourceNote = TempCurveRules.sourceNote(actualSource)
        val guide = TempCurveRules.guide(analysis.verdict, actualSource)

        return buildJsonObject {
            put("source", actualSource)
            put("requestedSource", requestedSource)
            put("sensor", sensorName)
            put("unit", "°C")
            put("windowMs", durationMs)
            put("intervalMs", intervalMs)
            put("readings", analysis.readings)
            put("samples", analysis.sampleCount)
            put("droppedSamples", analysis.droppedSamples)
            put("sampledSpanMs", analysis.spanMs)
            val rate = analysis.effectiveRateHz
            if (rate == null) put("effectiveRateHz", JsonNull) else put("effectiveRateHz", TempCurveRules.round2(rate))
            put("firstCelsius", TempCurveRules.round2(analysis.firstCelsius))
            put("lastCelsius", TempCurveRules.round2(analysis.lastCelsius))
            put("minCelsius", TempCurveRules.round2(analysis.minCelsius))
            put("maxCelsius", TempCurveRules.round2(analysis.maxCelsius))
            put("meanCelsius", TempCurveRules.round2(analysis.meanCelsius))
            put("deltaCelsius", TempCurveRules.round2(analysis.deltaCelsius))
            put("slopeCPerMin", TempCurveRules.round3(analysis.slopeCPerMin))
            val r2 = analysis.r2
            if (r2 == null) put("r2", JsonNull) else put("r2", TempCurveRules.round3(r2))
            put("linearity", analysis.linearity)
            val tc = analysis.trendConsistencyPct
            if (tc == null) put("trendConsistencyPct", JsonNull) else put("trendConsistencyPct", TempCurveRules.round1(tc))
            put("maxStepC", TempCurveRules.round2(analysis.maxStepC))
            val halfDrop = analysis.halfDropMs
            if (halfDrop == null) put("halfDropMs", JsonNull) else put("halfDropMs", halfDrop)
            put("verdict", analysis.verdict)
            put("verdictText", verdictText)
            put("sourceNote", sourceNote)
            put("guide", guide)
            putJsonArray("limits") { TempCurveRules.LIMITS.forEach { add(JsonPrimitive(it)) } }
        }.toString()
    }
}
