package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightWatchRulesTest {

    /* ------------------------------ helpers ----------------------------- */

    private fun num(v: Double): JsonElement = JsonPrimitive(v)
    private fun int(v: Int): JsonElement = JsonPrimitive(v)
    private fun str(v: String): JsonElement = JsonPrimitive(v)
    private fun bool(v: Boolean): JsonElement = JsonPrimitive(v)

    private fun parse(
        action: JsonElement? = null,
        duration: JsonElement? = null,
        sample: JsonElement? = null,
        dark: JsonElement? = null,
        bright: JsonElement? = null,
        debounce: JsonElement? = null,
        durationMin: JsonElement? = null,
    ): LightWatchArgs = LightWatchRules.parseArgs(action, duration, sample, dark, bright, debounce, durationMin)

    /* ----------------------------- parseArgs ---------------------------- */

    @Test fun parseArgsAllNullDefaults() {
        val a = parse()
        assertEquals("status", a.action)
        assertEquals(10000, a.durationMs)
        assertEquals(100, a.sampleMs)
        assertEquals(20.0, a.darkLux, 0.0)
        assertEquals(100.0, a.brightLux, 0.0)
        assertEquals(800, a.debounceMs)
        assertEquals(10, a.durationMin)
        assertNull(a.error)
    }

    @Test fun parseArgsAllJsonNullDefaults() {
        val a = parse(JsonNull, JsonNull, JsonNull, JsonNull, JsonNull, JsonNull, JsonNull)
        assertEquals("status", a.action)
        assertEquals(10000, a.durationMs)
        assertEquals(100, a.sampleMs)
        assertEquals(800, a.debounceMs)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitStatus() {
        val a = parse(action = str("status"))
        assertEquals("status", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitMonitor() {
        val a = parse(action = str("monitor"))
        assertEquals("monitor", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitHistory() {
        val a = parse(action = str("history"))
        assertEquals("history", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsActionCaseAndWhitespace() {
        assertEquals("monitor", parse(action = str("  MONITOR  ")).action)
        assertEquals("history", parse(action = str("History")).action)
        assertEquals("status", parse(action = str(" STATUS ")).action)
    }

    @Test fun parseArgsActionInvalidString() {
        val a = parse(action = str("auto"))
        assertEquals("ERROR: action 仅支持 status|monitor|history", a.error)
        assertEquals("auto", a.action)
    }

    @Test fun parseArgsActionEmptyString() {
        val a = parse(action = str("   "))
        assertEquals("ERROR: action 仅支持 status|monitor|history", a.error)
        assertEquals("status", a.action)
    }

    @Test fun parseArgsActionNumberRejected() {
        val a = parse(action = int(1))
        assertEquals("ERROR: action 需为字符串 status|monitor|history", a.error)
    }

    @Test fun parseArgsActionBooleanRejected() {
        val a = parse(action = bool(true))
        assertEquals("ERROR: action 需为字符串 status|monitor|history", a.error)
    }

    @Test fun parseArgsActionArrayRejected() {
        val a = parse(action = JsonArray(emptyList()))
        assertEquals("ERROR: action 需为字符串 status|monitor|history", a.error)
    }

    @Test fun parseArgsActionObjectRejected() {
        val a = parse(action = buildJsonObject { })
        assertEquals("ERROR: action 需为字符串 status|monitor|history", a.error)
    }

    @Test fun parseArgsDurationMinBoundary() {
        val a = parse(duration = int(1000))
        assertEquals(1000, a.durationMs)
        assertNull(a.error)
    }

    @Test fun parseArgsDurationMaxBoundary() {
        val a = parse(duration = int(30000))
        assertEquals(30000, a.durationMs)
        assertNull(a.error)
    }

    @Test fun parseArgsDurationBelowMin() {
        val a = parse(duration = int(999))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
        assertEquals(10000, a.durationMs)
    }

    @Test fun parseArgsDurationAboveMax() {
        val a = parse(duration = int(30001))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationStringRejected() {
        val a = parse(duration = str("10000"))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationFractionRejected() {
        val a = parse(duration = num(10000.5))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationBooleanRejected() {
        val a = parse(duration = bool(false))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationObjectRejected() {
        val a = parse(duration = buildJsonObject { })
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsSampleMinBoundary() {
        val a = parse(sample = int(50))
        assertEquals(50, a.sampleMs)
        assertNull(a.error)
    }

    @Test fun parseArgsSampleMaxBoundary() {
        val a = parse(sample = int(1000))
        assertEquals(1000, a.sampleMs)
        assertNull(a.error)
    }

    @Test fun parseArgsSampleBelowMin() {
        val a = parse(sample = int(49))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", a.error)
        assertEquals(100, a.sampleMs)
    }

    @Test fun parseArgsSampleAboveMax() {
        val a = parse(sample = int(1001))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", a.error)
    }

    @Test fun parseArgsSampleStringRejected() {
        val a = parse(sample = str("100"))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", a.error)
    }

    @Test fun parseArgsSampleFractionRejected() {
        val a = parse(sample = num(100.5))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", a.error)
    }

    @Test fun parseArgsSampleBooleanRejected() {
        val a = parse(sample = bool(true))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", a.error)
    }

    @Test fun parseArgsDarkMinBoundary() {
        val a = parse(dark = num(0.0))
        assertEquals(0.0, a.darkLux, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsDarkMaxBoundary() {
        val a = parse(dark = num(10000.0), bright = num(20000.0))
        assertEquals(10000.0, a.darkLux, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsDarkBelowMin() {
        val a = parse(dark = num(-0.1))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
        assertEquals(20.0, a.darkLux, 0.0)
    }

    @Test fun parseArgsDarkAboveMax() {
        val a = parse(dark = num(10000.1), bright = num(20000.0))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
    }

    @Test fun parseArgsDarkStringRejected() {
        val a = parse(dark = str("20"))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
    }

    @Test fun parseArgsDarkBooleanRejected() {
        val a = parse(dark = bool(true))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
    }

    @Test fun parseArgsDarkNaNRejected() {
        val a = parse(dark = num(Double.NaN))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
    }

    @Test fun parseArgsDarkInfinityRejected() {
        val a = parse(dark = num(Double.POSITIVE_INFINITY))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
    }

    @Test fun parseArgsBrightMinBoundary() {
        val a = parse(dark = num(0.0), bright = num(1.0))
        assertEquals(1.0, a.brightLux, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsBrightMaxBoundary() {
        val a = parse(bright = num(200000.0))
        assertEquals(200000.0, a.brightLux, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsBrightBelowMin() {
        val a = parse(dark = num(0.0), bright = num(0.9))
        assertEquals("ERROR: bright_lux 需为 1-200000 的数", a.error)
        assertEquals(100.0, a.brightLux, 0.0)
    }

    @Test fun parseArgsBrightAboveMax() {
        val a = parse(bright = num(200000.1))
        assertEquals("ERROR: bright_lux 需为 1-200000 的数", a.error)
    }

    @Test fun parseArgsBrightStringRejected() {
        val a = parse(bright = str("100"))
        assertEquals("ERROR: bright_lux 需为 1-200000 的数", a.error)
    }

    @Test fun parseArgsBrightNaNRejected() {
        val a = parse(bright = num(Double.NaN))
        assertEquals("ERROR: bright_lux 需为 1-200000 的数", a.error)
    }

    @Test fun parseArgsBrightArrayRejected() {
        val a = parse(bright = JsonArray(emptyList()))
        assertEquals("ERROR: bright_lux 需为 1-200000 的数", a.error)
    }

    @Test fun parseArgsDebounceMinBoundary() {
        val a = parse(debounce = int(0))
        assertEquals(0, a.debounceMs)
        assertNull(a.error)
    }

    @Test fun parseArgsDebounceMaxBoundary() {
        val a = parse(debounce = int(10000))
        assertEquals(10000, a.debounceMs)
        assertNull(a.error)
    }

    @Test fun parseArgsDebounceBelowMin() {
        val a = parse(debounce = int(-1))
        assertEquals("ERROR: debounce_ms 需为 0-10000 的整数", a.error)
        assertEquals(800, a.debounceMs)
    }

    @Test fun parseArgsDebounceAboveMax() {
        val a = parse(debounce = int(10001))
        assertEquals("ERROR: debounce_ms 需为 0-10000 的整数", a.error)
    }

    @Test fun parseArgsDebounceStringRejected() {
        val a = parse(debounce = str("800"))
        assertEquals("ERROR: debounce_ms 需为 0-10000 的整数", a.error)
    }

    @Test fun parseArgsDebounceFractionRejected() {
        val a = parse(debounce = num(800.5))
        assertEquals("ERROR: debounce_ms 需为 0-10000 的整数", a.error)
    }

    @Test fun parseArgsDurationMinMinBoundary() {
        val a = parse(action = str("history"), durationMin = int(1))
        assertEquals(1, a.durationMin)
        assertNull(a.error)
    }

    @Test fun parseArgsDurationMinMaxBoundary() {
        val a = parse(action = str("history"), durationMin = int(1440))
        assertEquals(1440, a.durationMin)
        assertNull(a.error)
    }

    @Test fun parseArgsDurationMinBelowMin() {
        val a = parse(action = str("history"), durationMin = int(0))
        assertEquals("ERROR: duration_min 需为 1-1440 的整数", a.error)
        assertEquals(10, a.durationMin)
    }

    @Test fun parseArgsDurationMinAboveMax() {
        val a = parse(action = str("history"), durationMin = int(1441))
        assertEquals("ERROR: duration_min 需为 1-1440 的整数", a.error)
    }

    @Test fun parseArgsDurationMinStringRejected() {
        val a = parse(action = str("history"), durationMin = str("10"))
        assertEquals("ERROR: duration_min 需为 1-1440 的整数", a.error)
    }

    @Test fun parseArgsDurationMinFractionRejected() {
        val a = parse(action = str("history"), durationMin = num(10.5))
        assertEquals("ERROR: duration_min 需为 1-1440 的整数", a.error)
    }

    @Test fun parseArgsDarkEqualsBrightRejected() {
        val a = parse(dark = num(100.0), bright = num(100.0))
        assertEquals("ERROR: dark_lux 必须小于 bright_lux（滞回带）", a.error)
    }

    @Test fun parseArgsDarkGreaterThanBrightRejected() {
        val a = parse(dark = num(200.0), bright = num(100.0))
        assertEquals("ERROR: dark_lux 必须小于 bright_lux（滞回带）", a.error)
    }

    @Test fun parseArgsHistoryRejectsDurationMs() {
        val a = parse(action = str("history"), duration = int(10000))
        assertEquals("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor", a.error)
    }

    @Test fun parseArgsHistoryRejectsSampleMs() {
        val a = parse(action = str("history"), sample = int(100))
        assertEquals("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor", a.error)
    }

    @Test fun parseArgsHistoryRejectsDarkLux() {
        val a = parse(action = str("history"), dark = num(20.0))
        assertEquals("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor", a.error)
    }

    @Test fun parseArgsHistoryRejectsBrightLux() {
        val a = parse(action = str("history"), bright = num(100.0))
        assertEquals("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor", a.error)
    }

    @Test fun parseArgsHistoryRejectsDebounceMs() {
        val a = parse(action = str("history"), debounce = int(800))
        assertEquals("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor", a.error)
    }

    @Test fun parseArgsStatusRejectsDurationMin() {
        val a = parse(action = str("status"), durationMin = int(10))
        assertEquals("ERROR: duration_min 仅支持 action=history", a.error)
    }

    @Test fun parseArgsMonitorRejectsDurationMin() {
        val a = parse(action = str("monitor"), durationMin = int(10))
        assertEquals("ERROR: duration_min 仅支持 action=history", a.error)
    }

    @Test fun parseArgsHistoryWithJsonNullsOk() {
        val a = parse(action = str("history"), duration = JsonNull, sample = JsonNull, dark = JsonNull, bright = JsonNull, debounce = JsonNull, durationMin = int(30))
        assertEquals("history", a.action)
        assertEquals(30, a.durationMin)
        assertNull(a.error)
    }

    @Test fun parseArgsMonitorWithAllParamsOk() {
        val a = parse(
            action = str("monitor"),
            duration = int(5000),
            sample = int(200),
            dark = num(10.0),
            bright = num(50.0),
            debounce = int(500),
        )
        assertEquals("monitor", a.action)
        assertEquals(5000, a.durationMs)
        assertEquals(200, a.sampleMs)
        assertEquals(10.0, a.darkLux, 0.0)
        assertEquals(50.0, a.brightLux, 0.0)
        assertEquals(500, a.debounceMs)
        assertNull(a.error)
    }

    @Test fun parseArgsValidationOrderActionBeforeDuration() {
        val a = parse(action = str("bogus"), duration = int(1))
        assertEquals("ERROR: action 仅支持 status|monitor|history", a.error)
    }

    @Test fun parseArgsValidationOrderDurationBeforeSample() {
        val a = parse(duration = int(1), sample = int(1))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsValidationOrderSampleBeforeDark() {
        val a = parse(sample = int(1), dark = num(-1.0))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", a.error)
    }

    @Test fun parseArgsValidationOrderDarkBeforeBright() {
        val a = parse(dark = num(-1.0), bright = num(-1.0))
        assertEquals("ERROR: dark_lux 需为 0-10000 的数", a.error)
    }

    @Test fun parseArgsHistoryMutexBeforeHysteresisCheck() {
        val a = parse(action = str("history"), dark = num(200.0), bright = num(100.0))
        assertEquals("ERROR: duration_ms/sample_ms/dark_lux/bright_lux/debounce_ms 仅支持 action=status|monitor", a.error)
    }

    /* ------------------------------ bandOf ------------------------------ */

    @Test fun bandOfDarkBoundary() {
        assertEquals("dark", LightWatchRules.bandOf(9.99))
        assertEquals("dark", LightWatchRules.bandOf(0.0))
        assertEquals("dark", LightWatchRules.bandOf(-5.0))
    }

    @Test fun bandOfDimBoundary() {
        assertEquals("dim", LightWatchRules.bandOf(10.0))
        assertEquals("dim", LightWatchRules.bandOf(49.99))
    }

    @Test fun bandOfIndoorBoundary() {
        assertEquals("indoor", LightWatchRules.bandOf(50.0))
        assertEquals("indoor", LightWatchRules.bandOf(299.99))
    }

    @Test fun bandOfBrightBoundary() {
        assertEquals("bright", LightWatchRules.bandOf(300.0))
        assertEquals("bright", LightWatchRules.bandOf(999.99))
    }

    @Test fun bandOfDaylightBoundary() {
        assertEquals("daylight", LightWatchRules.bandOf(1000.0))
        assertEquals("daylight", LightWatchRules.bandOf(9999.99))
    }

    @Test fun bandOfOutdoorBoundary() {
        assertEquals("outdoor", LightWatchRules.bandOf(10000.0))
        assertEquals("outdoor", LightWatchRules.bandOf(100000.0))
    }

    @Test fun bandsListExact() {
        assertEquals(listOf("dark", "dim", "indoor", "bright", "daylight", "outdoor"), LightWatchRules.BANDS)
    }

    /* ----------------------- automaton: light --------------------------- */

    @Test fun lightSeedBrightNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        assertEquals("bright", a.state)
        assertEquals("bright", a.seededLightState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightSeedDarkNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 5.0)
        assertEquals("dark", a.state)
        assertEquals("dark", a.seededLightState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightSeedUnknownNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 50.0)
        assertEquals("unknown", a.state)
        assertEquals("unknown", a.seededLightState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightBrightToDarkDebouncedEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(500L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(900L, 5.0)
        assertEquals("dark", a.state)
        assertEquals(1, a.events.size)
        val e = a.events[0]
        assertEquals(900L, e.atMs)
        assertEquals("became_dark", e.kind)
        assertEquals(5.0, e.lux ?: -1.0, 0.0)
        assertEquals("dark", e.band)
        assertNull(e.raw)
        assertNull(e.maxRange)
    }

    @Test fun lightBrightToDarkInsufficientNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, 5.0)
        a.observeLight(899L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightCandidateCancelledByHysteresis() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, 5.0)
        a.observeLight(300L, 50.0)
        a.observeLight(1000L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(1799L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(1800L, 5.0)
        assertEquals("dark", a.state)
        assertEquals(1, a.events.size)
        assertEquals("became_dark", a.events[0].kind)
        assertEquals(1800L, a.events[0].atMs)
    }

    @Test fun lightCandidateCancelledByReturnToOriginalState() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, 5.0)
        a.observeLight(300L, 150.0)
        a.observeLight(1000L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(1799L, 5.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(1800L, 5.0)
        assertEquals("dark", a.state)
        assertEquals(1, a.events.size)
        assertEquals("became_dark", a.events[0].kind)
        assertEquals(1800L, a.events[0].atMs)
    }

    @Test fun lightHysteresisSampleDoesNotChangeState() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, 50.0)
        a.observeLight(2000L, 50.0)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightDebounceZeroCommitsImmediatelyDark() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeLight(0L, 200.0)
        a.observeLight(10L, 5.0)
        assertEquals("dark", a.state)
        assertEquals(1, a.events.size)
        assertEquals(10L, a.events[0].atMs)
        assertEquals("became_dark", a.events[0].kind)
    }

    @Test fun lightDebounceZeroCommitsImmediatelyBright() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeLight(0L, 5.0)
        a.observeLight(10L, 150.0)
        assertEquals("bright", a.state)
        assertEquals(1, a.events.size)
        assertEquals("became_bright", a.events[0].kind)
        assertEquals(150.0, a.events[0].lux ?: -1.0, 0.0)
        assertEquals("indoor", a.events[0].band)
    }

    @Test fun lightUnknownCrossToBrightRequiresDebounce() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 50.0)
        a.observeLight(100L, 150.0)
        a.observeLight(899L, 150.0)
        assertEquals("unknown", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(900L, 150.0)
        assertEquals("bright", a.state)
        assertEquals(1, a.events.size)
        assertEquals("became_bright", a.events[0].kind)
        assertEquals(900L, a.events[0].atMs)
    }

    @Test fun lightUnknownCrossToDarkRequiresDebounce() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 50.0)
        a.observeLight(100L, 5.0)
        a.observeLight(900L, 5.0)
        assertEquals("dark", a.state)
        assertEquals(1, a.events.size)
        assertEquals("became_dark", a.events[0].kind)
        assertEquals(900L, a.events[0].atMs)
    }

    @Test fun lightUnknownCrossInsufficientNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 50.0)
        a.observeLight(100L, 150.0)
        a.observeLight(500L, 150.0)
        assertEquals("unknown", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightInvalidNaNIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, Double.NaN)
        a.observeLight(900L, Double.NaN)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightInvalidNegativeIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, -1.0)
        a.observeLight(900L, -0.1)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightInvalidInfinityIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, Double.POSITIVE_INFINITY)
        a.observeLight(200L, Double.NEGATIVE_INFINITY)
        assertEquals("bright", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightInvalidBeforeSeedDoesNotSeed() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeLight(0L, Double.NaN)
        a.observeLight(100L, -3.0)
        assertNull(a.seededLightState)
        assertEquals("unknown", a.state)
        a.observeLight(200L, 5.0)
        assertEquals("dark", a.seededLightState)
        assertEquals("dark", a.state)
        assertTrue(a.events.isEmpty())
    }

    @Test fun lightMultipleCrossings() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 100L)
        a.observeLight(0L, 200.0)
        a.observeLight(100L, 5.0)
        a.observeLight(200L, 5.0)
        a.observeLight(300L, 150.0)
        a.observeLight(400L, 150.0)
        assertEquals(2, a.events.size)
        assertEquals("became_dark", a.events[0].kind)
        assertEquals(200L, a.events[0].atMs)
        assertEquals("became_bright", a.events[1].kind)
        assertEquals(400L, a.events[1].atMs)
        assertEquals("bright", a.state)
    }

    @Test fun lightPendingTargetChangeResetsTimer() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 300L)
        a.observeLight(0L, 50.0)
        a.observeLight(100L, 5.0)
        a.observeLight(200L, 150.0)
        a.observeLight(499L, 150.0)
        assertEquals("unknown", a.state)
        assertTrue(a.events.isEmpty())
        a.observeLight(500L, 150.0)
        assertEquals("bright", a.state)
        assertEquals(1, a.events.size)
        assertEquals("became_bright", a.events[0].kind)
        assertEquals(500L, a.events[0].atMs)
    }

    @Test fun lightEventLuxAndBandRecorded() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeLight(0L, 5.0)
        a.observeLight(50L, 25000.0)
        val e = a.events.single()
        assertEquals("became_bright", e.kind)
        assertEquals(25000.0, e.lux ?: -1.0, 0.0)
        assertEquals("outdoor", e.band)
        assertEquals(50L, e.atMs)
    }

    /* --------------------- automaton: proximity ------------------------- */

    @Test fun proximitySeedNearNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeProximity(0L, 0.0, 5.0)
        assertEquals("near", a.proxState)
        assertEquals("near", a.seededProximityState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun proximitySeedFarNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeProximity(0L, 5.0, 5.0)
        assertEquals("far", a.proxState)
        assertEquals("far", a.seededProximityState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun proximityNearToFarDebouncedEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeProximity(0L, 0.0, 5.0)
        a.observeProximity(100L, 5.0, 5.0)
        a.observeProximity(899L, 5.0, 5.0)
        assertEquals("near", a.proxState)
        assertTrue(a.events.isEmpty())
        a.observeProximity(900L, 5.0, 5.0)
        assertEquals("far", a.proxState)
        val e = a.events.single()
        assertEquals("proximity_far", e.kind)
        assertEquals(900L, e.atMs)
        assertEquals(5.0, e.raw ?: -1.0, 0.0)
        assertEquals(5.0, e.maxRange ?: -1.0, 0.0)
        assertNull(e.lux)
        assertNull(e.band)
    }

    @Test fun proximityFarToNearDebouncedEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 500L)
        a.observeProximity(0L, 5.0, 5.0)
        a.observeProximity(100L, 0.0, 5.0)
        a.observeProximity(600L, 0.0, 5.0)
        assertEquals("near", a.proxState)
        val e = a.events.single()
        assertEquals("proximity_near", e.kind)
        assertEquals(600L, e.atMs)
        assertEquals(0.0, e.raw ?: -1.0, 0.0)
        assertEquals(5.0, e.maxRange ?: -1.0, 0.0)
    }

    @Test fun proximityInsufficientNoEvent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeProximity(0L, 0.0, 5.0)
        a.observeProximity(100L, 5.0, 5.0)
        a.observeProximity(500L, 5.0, 5.0)
        assertEquals("near", a.proxState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun proximityCandidateCancelledByReturn() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 800L)
        a.observeProximity(0L, 0.0, 5.0)
        a.observeProximity(100L, 5.0, 5.0)
        a.observeProximity(300L, 0.0, 5.0)
        a.observeProximity(1000L, 5.0, 5.0)
        assertEquals("near", a.proxState)
        assertTrue(a.events.isEmpty())
        a.observeProximity(1799L, 5.0, 5.0)
        assertEquals("near", a.proxState)
        assertTrue(a.events.isEmpty())
        a.observeProximity(1800L, 5.0, 5.0)
        assertEquals("far", a.proxState)
        val e = a.events.single()
        assertEquals("proximity_far", e.kind)
        assertEquals(1800L, e.atMs)
    }

    @Test fun proximityMaxRangeZeroIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, 0.0, 0.0)
        assertNull(a.seededProximityState)
        assertEquals("unknown", a.proxState)
        assertTrue(a.events.isEmpty())
    }

    @Test fun proximityMaxRangeNegativeIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, 0.0, -5.0)
        assertNull(a.seededProximityState)
        assertEquals("unknown", a.proxState)
    }

    @Test fun proximityNonFiniteRawIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, Double.NaN, 5.0)
        a.observeProximity(10L, Double.POSITIVE_INFINITY, 5.0)
        assertNull(a.seededProximityState)
        assertEquals("unknown", a.proxState)
    }

    @Test fun proximityNonFiniteMaxRangeIgnored() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, 0.0, Double.NaN)
        a.observeProximity(10L, 0.0, Double.POSITIVE_INFINITY)
        assertNull(a.seededProximityState)
    }

    @Test fun proximityDebounceZeroImmediate() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, 0.0, 5.0)
        a.observeProximity(10L, 5.0, 5.0)
        assertEquals("far", a.proxState)
        assertEquals(1, a.events.size)
        assertEquals("proximity_far", a.events[0].kind)
        assertEquals(10L, a.events[0].atMs)
    }

    @Test fun proximityRawEqualsMaxRangeIsFar() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, 5.0, 5.0)
        assertEquals("far", a.proxState)
    }

    @Test fun lightAndProximityStatesIndependent() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeLight(0L, 200.0)
        a.observeProximity(0L, 5.0, 5.0)
        assertEquals("bright", a.state)
        assertEquals("far", a.proxState)
        a.observeLight(10L, 5.0)
        assertEquals("dark", a.state)
        assertEquals("far", a.proxState)
        a.observeProximity(20L, 0.0, 5.0)
        assertEquals("near", a.proxState)
        assertEquals("dark", a.state)
        assertEquals(2, a.events.size)
        assertEquals("became_dark", a.events[0].kind)
        assertEquals("proximity_near", a.events[1].kind)
    }

    @Test fun proximityEventsDoNotTouchLightState() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeProximity(0L, 0.0, 5.0)
        a.observeProximity(10L, 5.0, 5.0)
        assertEquals("unknown", a.state)
        assertNull(a.seededLightState)
        assertEquals("far", a.proxState)
    }

    @Test fun lightEventsDoNotTouchProximityState() {
        val a = LightWatchRules.LightAutomaton(20.0, 100.0, 0L)
        a.observeLight(0L, 200.0)
        a.observeLight(10L, 5.0)
        assertEquals("unknown", a.proxState)
        assertNull(a.seededProximityState)
        assertEquals("dark", a.state)
    }

    /* ---------------------------- LightStats ---------------------------- */

    @Test fun statsInitialValues() {
        val s = LightWatchRules.LightStats()
        assertEquals(0, s.ticks)
        assertEquals(0, s.lightSamples)
        assertEquals(0, s.proximitySamples)
        assertNull(s.minLux)
        assertNull(s.maxLux)
        assertNull(s.meanLux)
        assertEquals(0, s.proximityNearSamples)
        assertEquals(0, s.proximityFarSamples)
    }

    @Test fun statsInitialBandCountsSixKeysZero() {
        val s = LightWatchRules.LightStats()
        assertEquals(LightWatchRules.BANDS, s.bandCounts.keys.toList())
        assertEquals(6, s.bandCounts.size)
        for (band in LightWatchRules.BANDS) assertEquals(0, s.bandCounts[band])
    }

    @Test fun statsRecordLightUpdatesMinMaxMean() {
        val s = LightWatchRules.LightStats()
        s.record(10.0, null, null)
        s.record(30.0, null, null)
        assertEquals(2, s.ticks)
        assertEquals(2, s.lightSamples)
        assertEquals(10.0, s.minLux ?: -1.0, 0.0)
        assertEquals(30.0, s.maxLux ?: -1.0, 0.0)
        assertEquals(20.0, s.meanLux ?: -1.0, 0.0)
    }

    @Test fun statsMeanIsUnroundedArithmeticMean() {
        val s = LightWatchRules.LightStats()
        s.record(10.0, null, null)
        s.record(20.0, null, null)
        s.record(31.0, null, null)
        assertEquals(61.0 / 3.0, s.meanLux ?: -1.0, 1e-12)
    }

    @Test fun statsBandCountsIncrement() {
        val s = LightWatchRules.LightStats()
        s.record(5.0, null, null)
        s.record(20.0, null, null)
        s.record(100.0, null, null)
        s.record(500.0, null, null)
        s.record(2000.0, null, null)
        s.record(20000.0, null, null)
        assertEquals(1, s.bandCounts["dark"])
        assertEquals(1, s.bandCounts["dim"])
        assertEquals(1, s.bandCounts["indoor"])
        assertEquals(1, s.bandCounts["bright"])
        assertEquals(1, s.bandCounts["daylight"])
        assertEquals(1, s.bandCounts["outdoor"])
    }

    @Test fun statsBandCountsAccumulate() {
        val s = LightWatchRules.LightStats()
        s.record(1.0, null, null)
        s.record(2.0, null, null)
        s.record(300.0, null, null)
        assertEquals(2, s.bandCounts["dark"])
        assertEquals(1, s.bandCounts["bright"])
    }

    @Test fun statsNullLightCountsTickOnly() {
        val s = LightWatchRules.LightStats()
        s.record(null, null, null)
        assertEquals(1, s.ticks)
        assertEquals(0, s.lightSamples)
        assertNull(s.meanLux)
    }

    @Test fun statsNaNLuxNotCounted() {
        val s = LightWatchRules.LightStats()
        s.record(Double.NaN, null, null)
        assertEquals(1, s.ticks)
        assertEquals(0, s.lightSamples)
        assertNull(s.minLux)
        assertNull(s.maxLux)
    }

    @Test fun statsInfiniteLuxNotCounted() {
        val s = LightWatchRules.LightStats()
        s.record(Double.POSITIVE_INFINITY, null, null)
        assertEquals(1, s.ticks)
        assertEquals(0, s.lightSamples)
    }

    @Test fun statsNegativeLuxNotCounted() {
        val s = LightWatchRules.LightStats()
        s.record(-1.0, null, null)
        assertEquals(1, s.ticks)
        assertEquals(0, s.lightSamples)
        assertEquals(0, s.bandCounts["dark"])
    }

    @Test fun statsZeroLuxCountedAsDark() {
        val s = LightWatchRules.LightStats()
        s.record(0.0, null, null)
        assertEquals(1, s.lightSamples)
        assertEquals(1, s.bandCounts["dark"])
    }

    @Test fun statsProximityNearFarCounts() {
        val s = LightWatchRules.LightStats()
        s.record(null, 0.0, 5.0)
        s.record(null, 5.0, 5.0)
        s.record(null, 1.0, 5.0)
        assertEquals(3, s.ticks)
        assertEquals(3, s.proximitySamples)
        assertEquals(2, s.proximityNearSamples)
        assertEquals(1, s.proximityFarSamples)
    }

    @Test fun statsProximityInvalidMaxRangeNotCounted() {
        val s = LightWatchRules.LightStats()
        s.record(null, 0.0, 0.0)
        s.record(null, 0.0, -1.0)
        assertEquals(2, s.ticks)
        assertEquals(0, s.proximitySamples)
    }

    @Test fun statsProximityNaNNotCounted() {
        val s = LightWatchRules.LightStats()
        s.record(null, Double.NaN, 5.0)
        s.record(null, 0.0, Double.NaN)
        assertEquals(2, s.ticks)
        assertEquals(0, s.proximitySamples)
    }

    @Test fun statsProximityNullNotCounted() {
        val s = LightWatchRules.LightStats()
        s.record(50.0, null, 5.0)
        assertEquals(1, s.ticks)
        assertEquals(1, s.lightSamples)
        assertEquals(0, s.proximitySamples)
    }

    @Test fun statsMixedValidAndInvalidTicks() {
        val s = LightWatchRules.LightStats()
        s.record(null, null, null)
        s.record(Double.NaN, Double.NaN, 5.0)
        s.record(100.0, 0.0, 5.0)
        assertEquals(3, s.ticks)
        assertEquals(1, s.lightSamples)
        assertEquals(1, s.proximitySamples)
        assertEquals(1, s.bandCounts["indoor"])
        assertEquals(1, s.proximityNearSamples)
    }

    /* ---------------------- limits / guide / round1 --------------------- */

    @Test fun limitsExactlySeven() {
        assertEquals(7, LightWatchRules.limits().size)
        assertEquals(7, LightWatchRules.LIMITS.size)
    }

    @Test fun limitsMentionNotBackgroundService() {
        assertTrue(LightWatchRules.limits()[0].contains("不是后台常驻监听"))
        assertTrue(LightWatchRules.limits()[0].contains("30 秒"))
    }

    @Test fun limitsMentionCalibrationCaveat() {
        assertTrue(LightWatchRules.limits()[1].contains("未经校准"))
        assertTrue(LightWatchRules.limits()[1].contains("饱和"))
    }

    @Test fun limitsMentionDefaultThresholds() {
        assertTrue(LightWatchRules.limits()[2].contains("dark_lux=20"))
        assertTrue(LightWatchRules.limits()[2].contains("bright_lux=100"))
    }

    @Test fun limitsMentionHysteresisAndDebounce() {
        val l = LightWatchRules.limits()[3]
        assertTrue(l.contains("滞回"))
        assertTrue(l.contains("debounce_ms"))
        assertTrue(l.contains("不补发"))
    }

    @Test fun limitsMentionProximityRawMaxRange() {
        val l = LightWatchRules.limits()[4]
        assertTrue(l.contains("raw < maxRange"))
        assertTrue(l.contains("不换算厘米"))
    }

    @Test fun limitsMentionKvChannel() {
        val l = LightWatchRules.limits()[5]
        assertTrue(l.contains("light_events"))
        assertTrue(l.contains("100 条"))
        assertTrue(l.contains("60KB"))
    }

    @Test fun limitsMentionStatusInstantAndSeed() {
        val l = LightWatchRules.limits()[6]
        assertTrue(l.contains("status 只反映调用瞬间的读数"))
        assertTrue(l.contains("不算事件"))
    }

    @Test fun guideStatusNonEmpty() {
        assertTrue(LightWatchRules.guideStatus("dark").isNotBlank())
        assertTrue(LightWatchRules.guideStatus("bright").isNotBlank())
        assertTrue(LightWatchRules.guideStatus("unknown").isNotBlank())
        assertTrue(LightWatchRules.guideStatus("unknown").contains("unknown"))
    }

    @Test fun guideMonitorVariants() {
        assertTrue(LightWatchRules.guideMonitor(0, 0).contains("没有有效光感读数"))
        assertTrue(LightWatchRules.guideMonitor(0, 10).contains("没有产生状态切换事件"))
        assertTrue(LightWatchRules.guideMonitor(2, 10).contains("2 条"))
        assertTrue(LightWatchRules.guideMonitor(2, 10).contains("light_events"))
    }

    @Test fun guideHistoryVariants() {
        assertTrue(LightWatchRules.guideHistory(0).contains("没有事件"))
        assertTrue(LightWatchRules.guideHistory(3).contains("3 条"))
        assertTrue(LightWatchRules.guideHistory(3).contains("100 条"))
    }

    @Test fun round1Normal() {
        assertEquals(12.3, LightWatchRules.round1(12.34), 0.0)
        assertEquals(12.4, LightWatchRules.round1(12.35), 0.0)
        assertEquals(0.0, LightWatchRules.round1(0.0), 0.0)
    }

    @Test fun round1NegativeZeroNormalized() {
        val r = LightWatchRules.round1(-0.0)
        assertEquals(0.0, r, 0.0)
        assertTrue(1.0 / r > 0.0)
    }

    @Test fun round1NegativeTinyNormalizedToPositiveZero() {
        val r = LightWatchRules.round1(-0.04)
        assertEquals(0.0, r, 0.0)
        assertTrue(1.0 / r > 0.0)
    }

    @Test fun round1NegativeValueKeepsSign() {
        assertEquals(-12.3, LightWatchRules.round1(-12.34), 0.0)
    }

    @Test fun constantsValues() {
        assertEquals("status", LightWatchRules.ACTION_STATUS)
        assertEquals("monitor", LightWatchRules.ACTION_MONITOR)
        assertEquals("history", LightWatchRules.ACTION_HISTORY)
        assertEquals("light_events", LightWatchRules.EVENT_NAMESPACE)
        assertEquals(10000, LightWatchRules.DEFAULT_DURATION_MS)
        assertEquals(1000..30000, LightWatchRules.DURATION_MS_RANGE)
        assertEquals(100, LightWatchRules.DEFAULT_SAMPLE_MS)
        assertEquals(50..1000, LightWatchRules.SAMPLE_MS_RANGE)
        assertEquals(20.0, LightWatchRules.DEFAULT_DARK_LUX, 0.0)
        assertEquals(100.0, LightWatchRules.DEFAULT_BRIGHT_LUX, 0.0)
        assertEquals(800, LightWatchRules.DEFAULT_DEBOUNCE_MS)
        assertEquals(0..10000, LightWatchRules.DEBOUNCE_MS_RANGE)
        assertEquals(10, LightWatchRules.DEFAULT_HISTORY_MINUTES)
        assertEquals(1..1440, LightWatchRules.HISTORY_MINUTES_RANGE)
        assertNotNull(LightWatchRules.DARK_LUX_RANGE)
        assertNotNull(LightWatchRules.BRIGHT_LUX_RANGE)
        assertFalse(LightWatchRules.limits().isEmpty())
    }
}
