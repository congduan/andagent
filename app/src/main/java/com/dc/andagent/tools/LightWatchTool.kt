package com.dc.andagent.tools

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.dc.andagent.events.EventStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
 * 环境光/接近传感器自动化（只读、零权限）：阈值状态机 + 防抖 + 事件记录。
 *
 * 只读：不改传感器配置、不申请权限、不发通知、不执行动作；仅把阈值事件写入 light_events KV。
 */
class LightWatchTool(private val context: Context) : Tool {
    override val name = "light_watch"
    override val description = "环境光/接近传感器自动化（只读、零权限）：action=status（默认）读取当前环境光 lux 与照度分档 band（dark/dim/indoor/bright/daylight/outdoor），按阈值给出 state（dark/bright/unknown），并返回 proximity（raw/maxRange/state，无接近传感器或读数时为 null）、阈值 thresholds（darkLux/brightLux/debounceMs）、最近事件 lastEvent（KV 通道 light_events/latest，无则 null）、排查建议 guide 与诚实边界 limits；status 只反映调用瞬间的读数，最多等待 1500ms 取首个光感读数。action=monitor 在 duration_ms 窗口内每 sample_ms 评估一次传感器最新读数（默认 duration_ms=10000、sample_ms=100、dark_lux=20、bright_lux=100、debounce_ms=800），用带滞回与防抖的状态机检测变亮/变暗（became_bright/became_dark）与接近/远离（proximity_near/proximity_far，raw < maxRange 为 near）事件，返回 windowMs、sampleMs、ticks（实际评估次数，按 sample_ms 评估并保证窗口末有一次评估）、lightSamples、proximitySamples、minLux/maxLux/meanLux、bandCounts（六档全给）、stateBefore/stateAfter、proximityStateBefore/proximityStateAfter、eventCount、events（每项含 atMs、kind，光感事件带 lux/band，接近事件带 raw/maxRange，不适用的键不输出）、thresholds、channel（namespace=light_events，keys=latest/history）、guide 与 limits；事件逐条写入 light_events KV（latest + history），写入失败不单独上报，可用 action=history 回读确认，只记录事件、不发通知、不自动执行任何动作。状态机口径：首个有效样本直接定初态且不发事件；lux < dark_lux 持续 debounce_ms 才判变暗，lux >= bright_lux 持续 debounce_ms 才判变亮，落在 [dark_lux, bright_lux) 滞回带内的样本不改变状态；候选期间回摆即取消；debounce_ms=0 时穿越样本当次提交；窗口结束时仍在计时的候选不补发；非有限或负值 lux 被忽略。精度口径：lux 与 minLux/maxLux/meanLux 输出保留一位小数，band/state/阈值判定均用未舍入原值（例如原值 19.99 会显示 lux=20.0 但 state=dark）。事件口径：events[] 与写入 KV 的事件 atMs 是提交事件那次评估的窗口内相对毫秒（≤ windowMs）；写入 KV 的 extra 还含 windowMs 与 source=light_watch，光感事件另带 lux/band、接近事件另带 raw/maxRange；status 的 proximity 在无接近传感器、有传感器但窗口内无有效读数、maxRange 非正或非有限时都为 null。action=history 读取最近 duration_min 分钟（默认 10）的 light_events 历史，返回 namespace、durationMin、count、events（透传原始事件）与 guide、limits。错误路径：传感器服务不可用、设备没有环境光传感器、无法注册监听、窗口/1500ms 内无光感读数均返回 ERROR 且不生成 JSON。只读：不改传感器配置、不申请权限、不写文件；不是后台常驻监听（窗口最长 30 秒），持续自动化需 cron/live 反复调用 monitor 或读 history；环境光传感器未校准且强光常饱和，lux 与分档仅粗略参考，阈值需按现场调整；接近传感器只区分 near/far 并原样回显 raw/maxRange，不换算厘米；事件仅存本机 KV（history 上限 100 条、约 60KB），不推送系统通知、不执行动作。"
    override val parameters = schemaOf(
        "action" to strParam("action：status（默认）读当前光线与接近状态 | monitor 窗口内采样并记录阈值事件 | history 读 light_events 事件历史"),
        "duration_ms" to intParam("monitor 可选：采样窗口毫秒，默认 10000，范围 1000-30000"),
        "sample_ms" to intParam("monitor 可选：评估间隔毫秒，默认 100，范围 50-1000"),
        "dark_lux" to numParam("status/monitor 可选：转暗阈值（lux），低于它并持续 debounce_ms 判为变暗，默认 20，范围 0-10000，必须小于 bright_lux"),
        "bright_lux" to numParam("status/monitor 可选：转亮阈值（lux），不低于它（>=）并持续 debounce_ms 判为变亮，默认 100，范围 1-200000"),
        "debounce_ms" to intParam("status/monitor 可选：防抖毫秒，候选状态需持续这么久才提交并产生事件，默认 800，范围 0-10000"),
        "duration_min" to intParam("history 可选：读取最近多少分钟的事件，默认 10，范围 1-1440"),
    )

    override suspend fun execute(args: JsonObject): String = try {
        executeInner(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "ERROR: ${e.message ?: e.javaClass.simpleName}"
    }

    private suspend fun executeInner(args: JsonObject): String {
        val parsed = LightWatchRules.parseArgs(
            args["action"],
            args["duration_ms"],
            args["sample_ms"],
            args["dark_lux"],
            args["bright_lux"],
            args["debounce_ms"],
            args["duration_min"],
        )
        if (parsed.error != null) return parsed.error

        if (parsed.action == LightWatchRules.ACTION_HISTORY) return historyAction(parsed)

        val sm = context.getSystemService(SensorManager::class.java)
            ?: return "ERROR: 传感器服务不可用"
        val lightSensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
            ?: return "ERROR: 设备没有环境光传感器，无法使用 light_watch"
        val proximitySensor = runCatching { sm.getDefaultSensor(Sensor.TYPE_PROXIMITY) }.getOrNull()

        return when (parsed.action) {
            LightWatchRules.ACTION_MONITOR -> monitorAction(sm, lightSensor, proximitySensor, parsed)
            else -> statusAction(sm, lightSensor, proximitySensor, parsed)
        }
    }

    /* ------------------------------ history ----------------------------- */

    private fun historyAction(parsed: LightWatchArgs): String {
        val raw = runCatching {
            EventStore.read(context, LightWatchRules.EVENT_NAMESPACE, parsed.durationMin)
        }.getOrNull()
        val root = raw?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val events = root?.get("events") as? JsonArray
        val parseFailed = raw == null || root == null || events == null
        val safeEvents = events ?: JsonArray(emptyList())
        val count = safeEvents.size
        return buildJsonObject {
            put("action", LightWatchRules.ACTION_HISTORY)
            put("namespace", LightWatchRules.EVENT_NAMESPACE)
            put("durationMin", parsed.durationMin)
            put("count", count)
            put("events", safeEvents)
            put("guide", LightWatchRules.guideHistory(count))
            putLimits()
            if (parseFailed) put("note", "读取事件历史失败或结果不是合法 JSON，已回落空事件数组")
        }.toString()
    }

    /* ------------------------------- status ----------------------------- */

    private sealed interface StatusOutcome {
        object RegisterFailed : StatusOutcome
        object Timeout : StatusOutcome
        data class Ok(val lux: Double, val proxRaw: Double?) : StatusOutcome
    }

    private class Readings {
        @Volatile var lux: Double? = null
        @Volatile var prox: Double? = null
    }

    private suspend fun statusAction(
        sm: SensorManager,
        lightSensor: Sensor,
        proximitySensor: Sensor?,
        parsed: LightWatchArgs,
    ): String {
        val outcome = readStatusOnce(sm, lightSensor, proximitySensor)
        val ok = when (outcome) {
            StatusOutcome.RegisterFailed -> return "ERROR: 无法注册环境光传感器监听"
            StatusOutcome.Timeout -> return "ERROR: 读取环境光超时（1500ms 内没有数据）"
            is StatusOutcome.Ok -> outcome
        }
        val lux = ok.lux
        val proxRaw = ok.proxRaw
        val automaton = LightWatchRules.LightAutomaton(parsed.darkLux, parsed.brightLux, parsed.debounceMs.toLong())
        automaton.observeLight(0L, lux)
        val state = automaton.state
        val lastEvent: JsonElement = runCatching {
            KvStore(context).get(LightWatchRules.EVENT_NAMESPACE, "latest")
        }.getOrNull() ?: JsonNull
        return buildJsonObject {
            put("action", LightWatchRules.ACTION_STATUS)
            put("lightSensor", lightSensor.name)
            if (proximitySensor == null) put("proximitySensor", JsonNull) else put("proximitySensor", proximitySensor.name)
            put("lux", LightWatchRules.round1(lux))
            put("band", LightWatchRules.bandOf(lux))
            put("state", state)
            putJsonObject("thresholds") {
                put("darkLux", parsed.darkLux)
                put("brightLux", parsed.brightLux)
                put("debounceMs", parsed.debounceMs)
            }
            val maxRange = proximitySensor?.maximumRange?.toDouble()
            if (proximitySensor == null || proxRaw == null || maxRange == null ||
                !maxRange.isFinite() || maxRange <= 0.0
            ) {
                put("proximity", JsonNull)
            } else {
                val proxState = if (proxRaw < maxRange) "near" else "far"
                putJsonObject("proximity") {
                    put("raw", proxRaw)
                    put("maxRange", maxRange)
                    put("state", proxState)
                }
            }
            put("lastEvent", lastEvent)
            put("guide", LightWatchRules.guideStatus(state))
            putLimits()
        }.toString()
    }

    private suspend fun readStatusOnce(
        sm: SensorManager,
        lightSensor: Sensor,
        proximitySensor: Sensor?,
    ): StatusOutcome = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val readings = Readings()
        var registerFailed = false
        lateinit var finishRunnable: Runnable
        lateinit var finish: () -> Unit

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.isEmpty()) return
                when (event.sensor.type) {
                    Sensor.TYPE_LIGHT -> {
                        val lux = v[0].toDouble()
                        if (lux.isFinite() && lux >= 0.0) {
                            readings.lux = lux
                            if (!done.get()) finish()
                        }
                    }
                    Sensor.TYPE_PROXIMITY -> {
                        val prox = v[0].toDouble()
                        if (prox.isFinite()) readings.prox = prox
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // 光感/接近检测不依赖精度回调。
            }
        }

        finish = {
            if (done.compareAndSet(false, true)) {
                handler.removeCallbacks(finishRunnable)
                runCatching { sm.unregisterListener(listener) }
                val lux = readings.lux
                val prox = readings.prox
                val outcome = when {
                    registerFailed -> StatusOutcome.RegisterFailed
                    lux == null -> StatusOutcome.Timeout
                    else -> StatusOutcome.Ok(lux, prox)
                }
                if (cont.isActive) cont.resume(outcome)
            }
        }

        finishRunnable = Runnable { finish() }

        handler.post {
            if (done.get()) return@post
            val registered = runCatching {
                sm.registerListener(listener, lightSensor, SensorManager.SENSOR_DELAY_UI, handler)
            }.getOrDefault(false)
            if (!registered) {
                registerFailed = true
                finish()
                return@post
            }
            if (proximitySensor != null) {
                runCatching {
                    sm.registerListener(listener, proximitySensor, SensorManager.SENSOR_DELAY_UI, handler)
                }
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

    /* ------------------------------ monitor ----------------------------- */

    private sealed interface MonitorOutcome {
        object RegisterFailed : MonitorOutcome
        object NoData : MonitorOutcome
        data class Ok(val automaton: LightWatchRules.LightAutomaton, val stats: LightWatchRules.LightStats) : MonitorOutcome
    }

    private suspend fun monitorAction(
        sm: SensorManager,
        lightSensor: Sensor,
        proximitySensor: Sensor?,
        parsed: LightWatchArgs,
    ): String {
        val outcome = collectMonitor(sm, lightSensor, proximitySensor, parsed)
        val ok = when (outcome) {
            MonitorOutcome.RegisterFailed -> return "ERROR: 无法注册环境光传感器监听"
            MonitorOutcome.NoData -> return "ERROR: 读取环境光超时（${parsed.durationMs}ms 内没有数据）"
            is MonitorOutcome.Ok -> outcome
        }
        val automaton = ok.automaton
        val stats = ok.stats
        val events = automaton.events
        for (e in events) {
            runCatching {
                val extra = buildJsonObject {
                    put("atMs", e.atMs)
                    put("windowMs", parsed.durationMs)
                    put("source", "light_watch")
                    if (e.kind == "became_bright" || e.kind == "became_dark") {
                        e.lux?.let { put("lux", LightWatchRules.round1(it)) }
                        e.band?.let { put("band", it) }
                    } else {
                        e.raw?.let { put("raw", it) }
                        e.maxRange?.let { put("maxRange", it) }
                    }
                }
                EventStore.put(context, LightWatchRules.EVENT_NAMESPACE, EventStore.event(e.kind, extra))
            }
        }
        val proxBefore = automaton.seededProximityState
        val proxAfter = if (proxBefore == null) null else automaton.proxState
        return buildJsonObject {
            put("action", LightWatchRules.ACTION_MONITOR)
            put("lightSensor", lightSensor.name)
            if (proximitySensor == null) put("proximitySensor", JsonNull) else put("proximitySensor", proximitySensor.name)
            put("windowMs", parsed.durationMs)
            put("sampleMs", parsed.sampleMs)
            put("ticks", stats.ticks)
            put("lightSamples", stats.lightSamples)
            put("proximitySamples", stats.proximitySamples)
            putNullableNumber("minLux", stats.minLux?.let { LightWatchRules.round1(it) })
            putNullableNumber("maxLux", stats.maxLux?.let { LightWatchRules.round1(it) })
            putNullableNumber("meanLux", stats.meanLux?.let { LightWatchRules.round1(it) })
            putJsonObject("bandCounts") {
                for (band in LightWatchRules.BANDS) {
                    put(band, stats.bandCounts[band] ?: 0)
                }
            }
            put("stateBefore", automaton.seededLightState ?: "unknown")
            put("stateAfter", automaton.state)
            if (proxBefore == null) put("proximityStateBefore", JsonNull) else put("proximityStateBefore", proxBefore)
            if (proxAfter == null) put("proximityStateAfter", JsonNull) else put("proximityStateAfter", proxAfter)
            put("eventCount", events.size)
            putJsonArray("events") {
                for (e in events) {
                    add(buildJsonObject {
                        put("atMs", e.atMs)
                        put("kind", e.kind)
                        if (e.kind == "became_bright" || e.kind == "became_dark") {
                            e.lux?.let { put("lux", LightWatchRules.round1(it)) }
                            e.band?.let { put("band", it) }
                        } else {
                            e.raw?.let { put("raw", it) }
                            e.maxRange?.let { put("maxRange", it) }
                        }
                    })
                }
            }
            putJsonObject("thresholds") {
                put("darkLux", parsed.darkLux)
                put("brightLux", parsed.brightLux)
                put("debounceMs", parsed.debounceMs)
            }
            putJsonObject("channel") {
                put("namespace", LightWatchRules.EVENT_NAMESPACE)
                putJsonArray("keys") {
                    add(JsonPrimitive("latest"))
                    add(JsonPrimitive("history"))
                }
            }
            put("guide", LightWatchRules.guideMonitor(events.size, stats.lightSamples))
            putLimits()
        }.toString()
    }

    private suspend fun collectMonitor(
        sm: SensorManager,
        lightSensor: Sensor,
        proximitySensor: Sensor?,
        parsed: LightWatchArgs,
    ): MonitorOutcome = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val readings = Readings()
        val automaton = LightWatchRules.LightAutomaton(parsed.darkLux, parsed.brightLux, parsed.debounceMs.toLong())
        val stats = LightWatchRules.LightStats()
        val start = SystemClock.elapsedRealtime()
        val durationMs = parsed.durationMs.toLong()
        val deadline = start + durationMs
        val proxMax = proximitySensor?.maximumRange?.toDouble() ?: 0.0
        val proxMaxValid: Double? = if (proximitySensor != null && proxMax.isFinite() && proxMax > 0.0) proxMax else null
        var tickIndex = 0
        var registerFailed = false
        lateinit var tickRunnable: Runnable
        lateinit var deadlineRunnable: Runnable

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.isEmpty()) return
                when (event.sensor.type) {
                    Sensor.TYPE_LIGHT -> {
                        val lux = v[0].toDouble()
                        if (lux.isFinite() && lux >= 0.0) readings.lux = lux
                    }
                    Sensor.TYPE_PROXIMITY -> {
                        val prox = v[0].toDouble()
                        if (prox.isFinite()) readings.prox = prox
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // 光感/接近检测不依赖精度回调。
            }
        }

        fun finish() {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacks(tickRunnable)
            handler.removeCallbacks(deadlineRunnable)
            runCatching { sm.unregisterListener(listener) }
            val outcome = when {
                registerFailed -> MonitorOutcome.RegisterFailed
                stats.lightSamples == 0 -> MonitorOutcome.NoData
                else -> MonitorOutcome.Ok(automaton, stats)
            }
            if (cont.isActive) cont.resume(outcome)
        }

        fun evaluate(tMs: Long) {
            val lux = readings.lux
            val prox = readings.prox
            if (lux != null) {
                automaton.observeLight(tMs, lux)
            }
            if (prox != null && proxMaxValid != null) {
                automaton.observeProximity(tMs, prox, proxMaxValid)
            }
            stats.record(lux, prox, proxMaxValid)
        }

        tickRunnable = Runnable {
            if (done.get()) return@Runnable
            val now = SystemClock.elapsedRealtime()
            val tMs = (now - start).coerceIn(0L, durationMs)
            evaluate(tMs)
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
            evaluate(durationMs)
            finish()
        }

        handler.post {
            if (done.get()) return@post
            val registered = runCatching {
                sm.registerListener(listener, lightSensor, SensorManager.SENSOR_DELAY_UI, handler)
            }.getOrDefault(false)
            if (!registered) {
                registerFailed = true
                finish()
                return@post
            }
            if (proximitySensor != null) {
                runCatching {
                    sm.registerListener(listener, proximitySensor, SensorManager.SENSOR_DELAY_UI, handler)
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

    companion object {
        private const val STATUS_WAIT_MS = 1500L
    }
}

private fun JsonObjectBuilder.putLimits() {
    putJsonArray("limits") { LightWatchRules.limits().forEach { add(JsonPrimitive(it)) } }
}

private fun JsonObjectBuilder.putNullableNumber(key: String, value: Double?) {
    if (value == null) put(key, JsonNull) else put(key, value)
}
