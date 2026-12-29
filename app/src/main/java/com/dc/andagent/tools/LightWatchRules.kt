package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * 环境光/接近传感器自动化规则（阈值状态机 + 防抖 + 照度分档 + 统计）。
 * 纯 JVM：不依赖 Android，不抛异常，坏输入返回 error 字符串。
 */
data class LightWatchArgs(
    val action: String,
    val durationMs: Int,
    val sampleMs: Int,
    val darkLux: Double,
    val brightLux: Double,
    val debounceMs: Int,
    val durationMin: Int,
    val error: String?,
)

data class LightEvent(
    val atMs: Long,
    val kind: String,
    val lux: Double? = null,
    val band: String? = null,
    val raw: Double? = null,
    val maxRange: Double? = null,
)

object LightWatchRules {
    const val ACTION_STATUS = "status"
    const val ACTION_MONITOR = "monitor"
    const val ACTION_HISTORY = "history"
    const val EVENT_NAMESPACE = "light_events"

    const val DEFAULT_DURATION_MS = 10000
    val DURATION_MS_RANGE = 1000..30000
    const val DEFAULT_SAMPLE_MS = 100
    val SAMPLE_MS_RANGE = 50..1000
    const val DEFAULT_DARK_LUX = 20.0
    val DARK_LUX_RANGE = 0.0..10000.0
    const val DEFAULT_BRIGHT_LUX = 100.0
    val BRIGHT_LUX_RANGE = 1.0..200000.0
    const val DEFAULT_DEBOUNCE_MS = 800
    val DEBOUNCE_MS_RANGE = 0..10000
    const val DEFAULT_HISTORY_MINUTES = 10
    val HISTORY_MINUTES_RANGE = 1..1440

    val BANDS: List<String> = listOf("dark", "dim", "indoor", "bright", "daylight", "outdoor")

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
        darkLuxRaw: JsonElement?,
        brightLuxRaw: JsonElement?,
        debounceMsRaw: JsonElement?,
        durationMinRaw: JsonElement?,
    ): LightWatchArgs {
        var action = ACTION_STATUS
        var durationMs = DEFAULT_DURATION_MS
        var sampleMs = DEFAULT_SAMPLE_MS
        var darkLux = DEFAULT_DARK_LUX
        var brightLux = DEFAULT_BRIGHT_LUX
        var debounceMs = DEFAULT_DEBOUNCE_MS
        var durationMin = DEFAULT_HISTORY_MINUTES

        fun fail(error: String) = LightWatchArgs(
            action, durationMs, sampleMs, darkLux, brightLux, debounceMs, durationMin, error,
        )

        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return fail("ERROR: action 需为字符串 status|monitor|history")
            }
            val a = p.content.trim().lowercase(Locale.ROOT)
            if (a != ACTION_STATUS && a != ACTION_MONITOR && a != ACTION_HISTORY) {
                return LightWatchArgs(
                    a.ifEmpty { ACTION_STATUS },
                    durationMs, sampleMs, darkLux, brightLux, debounceMs, durationMin,
                    "ERROR: action 仅支持 status|monitor|history",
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

        var darkExplicit = false
        if (darkLuxRaw != null && darkLuxRaw !is JsonNull) {
            darkExplicit = true
            val v = parseDoubleRaw(darkLuxRaw)
            if (v == null || v.isNaN() || v.isInfinite() ||
                v < DARK_LUX_RANGE.start || v > DARK_LUX_RANGE.endInclusive
            ) {
                return fail("ERROR: dark_lux 需为 0-10000 的数")
            }
            darkLux = v
        }

        var brightExplicit = false
        if (brightLuxRaw != null && brightLuxRaw !is JsonNull) {
            brightExplicit = true
            val v = parseDoubleRaw(brightLuxRaw)
            if (v == null || v.isNaN() || v.isInfinite() ||
                v < BRIGHT_LUX_RANGE.start || v > BRIGHT_LUX_RANGE.endInclusive
            ) {
                return fail("ERROR: bright_lux 需为 1-200000 的数")
            }
            brightLux = v
        }

        var debounceExplicit = false
        if (debounceMsRaw != null && debounceMsRaw !is JsonNull) {
            debounceExplicit = true
            val v = parseIntRaw(debounceMsRaw)
            if (v == null || v !in DEBOUNCE_MS_RANGE) {
                return fail("ERROR: debounce_ms 需为 0-10000 的整数")
            }
            debounceMs = v
        }

        var durationMinExplicit = false
        if (durationMinRaw != null && durationMinRaw !is JsonNull) {
            durationMinExplicit = true
            val v = parseIntRaw(durationMinRaw)
            if (v == null || v !in HISTORY_MINUTES_RANGE) {
                return fail("ERROR: duration_min 需为 1-1440 的整数")
            }
            durationMin = v
        }

        if (action == ACTION_HISTORY && (durationExplicit || sampleExplicit || darkExplicit || brightExplicit || debounceExplicit)) {
            return fail("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor")
        }
        if ((action == ACTION_STATUS || action == ACTION_MONITOR) && durationMinExplicit) {
            return fail("ERROR: duration_min 仅支持 action=history")
        }
        if (darkLux >= brightLux) {
            return fail("ERROR: dark_lux 必须小于 bright_lux（滞回带）")
        }
        return LightWatchArgs(action, durationMs, sampleMs, darkLux, brightLux, debounceMs, durationMin, null)
    }

    /* ------------------------------ band -------------------------------- */

    fun bandOf(lux: Double): String = when {
        lux < 10.0 -> "dark"
        lux < 50.0 -> "dim"
        lux < 300.0 -> "indoor"
        lux < 1000.0 -> "bright"
        lux < 10000.0 -> "daylight"
        else -> "outdoor"
    }

    /* --------------------------- automaton ------------------------------ */

    /**
     * 带滞回与防抖的阈值状态机：光感与接近各一套状态，互不影响。
     * 首个有效样本直接定初态（不发事件）；之后需候选目标持续 debounceMs 才提交并发事件。
     * 窗口结束时不补发仍在计时的候选。
     */
    class LightAutomaton(
        private val darkLux: Double,
        private val brightLux: Double,
        private val debounceMs: Long,
    ) {
        var state: String = "unknown"
            private set
        var proxState: String = "unknown"
            private set

        private var hasLight = false
        private var hasProx = false
        private var initialLightState: String? = null
        private var initialProxState: String? = null

        private var pendingLightTarget: String? = null
        private var pendingLightSince: Long = 0L
        private var pendingProxTarget: String? = null
        private var pendingProxSince: Long = 0L

        private val _events = ArrayList<LightEvent>()
        val events: List<LightEvent> get() = _events

        /** 窗口内首个有效光感样本定出的初态；无有效样本为 null。 */
        val seededLightState: String? get() = initialLightState

        /** 窗口内首个有效接近样本定出的初态；无有效样本为 null。 */
        val seededProximityState: String? get() = initialProxState

        fun observeLight(tMs: Long, lux: Double) {
            if (!lux.isFinite() || lux < 0.0) return
            if (!hasLight) {
                hasLight = true
                val seeded = when {
                    lux >= brightLux -> "bright"
                    lux < darkLux -> "dark"
                    else -> "unknown"
                }
                state = seeded
                initialLightState = seeded
                return
            }
            val target = when {
                lux >= brightLux -> "bright"
                lux < darkLux -> "dark"
                else -> null
            }
            if (target == null || target == state) {
                pendingLightTarget = null
                return
            }
            if (pendingLightTarget != target) {
                pendingLightTarget = target
                pendingLightSince = tMs
            }
            if (tMs - pendingLightSince >= debounceMs) {
                state = target
                _events.add(
                    LightEvent(
                        atMs = tMs,
                        kind = if (target == "bright") "became_bright" else "became_dark",
                        lux = lux,
                        band = bandOf(lux),
                    ),
                )
                pendingLightTarget = null
            }
        }

        fun observeProximity(tMs: Long, raw: Double, maxRange: Double) {
            if (!raw.isFinite() || !maxRange.isFinite() || maxRange <= 0.0) return
            val near = raw < maxRange
            if (!hasProx) {
                hasProx = true
                val seeded = if (near) "near" else "far"
                proxState = seeded
                initialProxState = seeded
                return
            }
            val target = if (near) "near" else "far"
            if (target == proxState) {
                pendingProxTarget = null
                return
            }
            if (pendingProxTarget != target) {
                pendingProxTarget = target
                pendingProxSince = tMs
            }
            if (tMs - pendingProxSince >= debounceMs) {
                proxState = target
                _events.add(
                    LightEvent(
                        atMs = tMs,
                        kind = if (near) "proximity_near" else "proximity_far",
                        raw = raw,
                        maxRange = maxRange,
                    ),
                )
                pendingProxTarget = null
            }
        }
    }

    /* ------------------------------ stats ------------------------------- */

    class LightStats {
        var ticks: Int = 0
            private set
        var lightSamples: Int = 0
            private set
        var proximitySamples: Int = 0
            private set
        var minLux: Double? = null
            private set
        var maxLux: Double? = null
            private set
        var proximityNearSamples: Int = 0
            private set
        var proximityFarSamples: Int = 0
            private set

        private var sumLux: Double = 0.0
        private val _bandCounts = linkedMapOf<String, Int>().apply {
            BANDS.forEach { put(it, 0) }
        }
        val bandCounts: Map<String, Int> get() = _bandCounts.toMap()
        val meanLux: Double? get() = if (lightSamples == 0) null else sumLux / lightSamples

        fun record(lightLux: Double?, proxRaw: Double?, proxMaxRange: Double?) {
            ticks++
            if (lightLux != null && lightLux.isFinite() && lightLux >= 0.0) {
                lightSamples++
                sumLux += lightLux
                val mn = minLux
                if (mn == null || lightLux < mn) minLux = lightLux
                val mx = maxLux
                if (mx == null || lightLux > mx) maxLux = lightLux
                val band = bandOf(lightLux)
                _bandCounts[band] = (_bandCounts[band] ?: 0) + 1
            }
            if (proxRaw != null && proxMaxRange != null &&
                proxRaw.isFinite() && proxMaxRange.isFinite() && proxMaxRange > 0.0
            ) {
                proximitySamples++
                if (proxRaw < proxMaxRange) proximityNearSamples++ else proximityFarSamples++
            }
        }
    }

    /* ------------------------------ 文案 -------------------------------- */

    fun limits(): List<String> = LIMITS

    val LIMITS: List<String> = listOf(
        "只在 duration_ms 窗口内定时采样（最长 30 秒），不是后台常驻监听；窗口之外的光线变化不会被记录，持续自动化需 cron/live 反复调用 monitor 或读 history。",
        "环境光传感器多数未经校准、强光段常饱和封顶，lux 绝对值与分档只是粗略参考，不能用于计量、摄影曝光或健康判断。",
        "分档区间与默认阈值（dark_lux=20 / bright_lux=100 lx）是经验值，受机型、贴膜、遮挡与手机朝向影响很大，需按现场调整阈值。",
        "阈值判定带滞回：只有 lux < dark_lux 才判转暗、lux >= bright_lux 才判转亮，落在 [dark_lux, bright_lux) 滞回带内的样本不改变状态；防抖不保证恰好在 debounce_ms 生效——候选需在首次越过阈值后持续满足至少 debounce_ms，并在之后的某次评估（受 sample_ms 与调度延迟影响）提交，期间回摆即取消候选；窗口结束时未提交的候选不补发。",
        "接近传感器多为二元输出（0 或最大距离），单位与量程因机型而异；本工具只区分 near/far（raw < maxRange 为 near）并原样回显 raw 与 maxRange，不换算厘米。部分机型接近与光感共用开孔，遮挡会互相影响。",
        "事件只写入本机 KV 通道 light_events（latest + history，history 由 EventHistory 维护上限 100 条、约 60KB），写入失败不单独上报（可用 action=history 回读确认），不推送系统通知、不自动执行任何动作、不落文件。",
        "窗口内没有有效光感读数（设备无环境光传感器、传感器被占用或异常）时提前报错不生成 JSON；status 只反映调用瞬间的读数，初始状态由首个样本直接判定且不算事件。",
    )

    fun guideStatus(state: String): String = when (state) {
        "dark" -> "当前光线偏暗（低于 dark_lux 判为暗）：如需观察由暗变亮，请把手机屏幕朝向光源并用 action=monitor 采样一段时间，或按现场光线调整 dark_lux/bright_lux；status 只反映调用瞬间读数，初始状态不算事件。"
        "bright" -> "当前光线充足（不低于 bright_lux 判为亮）：如需观察由亮变暗，请用 action=monitor 在窗口内持续采样；status 只反映调用瞬间读数，初始状态不算事件。"
        else -> "当前照度落在 [dark_lux, bright_lux) 滞回带内，状态暂记为 unknown：可用 action=monitor 观察持续变化，或按现场光线调整 dark_lux/bright_lux 阈值；status 只反映调用瞬间读数。"
    }

    fun guideMonitor(eventCount: Int, lightSamples: Int): String {
        if (lightSamples <= 0) {
            return "窗口内没有有效光感读数：请确认设备有环境光传感器、未被遮挡/占用后重试。"
        }
        if (eventCount <= 0) {
            return "窗口内没有产生状态切换事件：初始状态由首个样本直接判定且不算事件；只有持续 debounce_ms 越过阈值才会记录变亮/变暗/接近/远离。可把手机屏幕朝向光源、延长 duration_ms，或按现场光线调整 dark_lux/bright_lux（必须 dark_lux < bright_lux）；事件会尝试写入 light_events KV（写入失败不单独上报），可再用 action=history 或 cron/live 读取。"
        }
        return "已检测到 $eventCount 条状态切换事件并尝试写入 light_events KV（写入失败不单独上报，可用 action=history 回读确认）：持续自动化可用 cron/live 定期调用 monitor 再读事件或 history；想让天亮自动播报可定时调用 monitor 后读取 became_bright 事件。"
    }

    fun guideHistory(count: Int): String {
        if (count <= 0) {
            return "最近窗口内没有事件：light_events 为空或时间超过 duration_min；可先调用 action=monitor 采样生成事件，或加大 duration_min 后重试。"
        }
        return "共读到 $count 条事件：可用 duration_min 调整时间范围；历史仅保留最近 100 条（约 60KB），需要持续自动化请用 cron/live 定期调用 monitor 并把事件另行保存。"
    }

    fun round1(v: Double): Double {
        val r = Math.round(v * 10.0) / 10.0
        return if (r == 0.0) 0.0 else r
    }
}
