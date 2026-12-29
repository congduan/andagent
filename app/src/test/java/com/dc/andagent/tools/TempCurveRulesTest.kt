package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TempCurveRulesTest {

    /* ------------------------------ helpers ----------------------------- */

    private fun linearSamples(
        startC: Double,
        slopePerMin: Double,
        durationMs: Long,
        stepMs: Long = 30000L,
    ): List<TempSample> {
        val out = ArrayList<TempSample>()
        var t = 0L
        while (t <= durationMs) {
            out.add(TempSample(t, startC + slopePerMin * (t / 60000.0)))
            t += stepMs
        }
        return out
    }

    private fun samples(vararg pairs: Pair<Long, Double>): List<TempSample> =
        pairs.map { TempSample(it.first, it.second) }

    private fun parse(
        duration: JsonPrimitive? = null,
        interval: JsonPrimitive? = null,
        source: JsonPrimitive? = null,
    ): TempArgs = TempCurveRules.parseArgs(duration, interval, source)

    /* ----------------------------- parseArgs ---------------------------- */

    @Test fun parseArgsAllNullDefaults() {
        val a = TempCurveRules.parseArgs(null, null, null)
        assertEquals(60000, a.durationMs)
        assertEquals(1000, a.intervalMs)
        assertEquals("auto", a.source)
        assertNull(a.error)
    }

    @Test fun parseArgsJsonNullDefaults() {
        val a = TempCurveRules.parseArgs(JsonNull, JsonNull, JsonNull)
        assertEquals(60000, a.durationMs)
        assertEquals(1000, a.intervalMs)
        assertEquals("auto", a.source)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitDefaults() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000), JsonPrimitive("auto"))
        assertEquals(60000, a.durationMs)
        assertEquals(1000, a.intervalMs)
        assertEquals("auto", a.source)
        assertNull(a.error)
    }

    @Test fun parseArgsMinBoundaries() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(200))
        assertEquals(5000, a.durationMs)
        assertEquals(200, a.intervalMs)
        assertNull(a.error)
    }

    @Test fun parseArgsMaxBoundaries() {
        val a = parse(JsonPrimitive(600000), JsonPrimitive(10000))
        assertEquals(600000, a.durationMs)
        assertEquals(10000, a.intervalMs)
        assertNull(a.error)
    }

    @Test fun parseArgsDurationBelowMin() {
        val a = parse(JsonPrimitive(4999))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
        assertEquals(60000, a.durationMs)
        assertEquals(1000, a.intervalMs)
        assertEquals("auto", a.source)
    }

    @Test fun parseArgsDurationAboveMax() {
        val a = parse(JsonPrimitive(600001))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsDurationString() {
        val a = parse(JsonPrimitive("60000"))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsDurationBoolean() {
        val a = parse(JsonPrimitive(true))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsDurationArray() {
        val a = TempCurveRules.parseArgs(JsonArray(listOf(JsonPrimitive(60000))), null, null)
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsDurationDecimal() {
        val a = parse(JsonPrimitive(1000.5))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsDurationDecimalString() {
        val a = parse(JsonPrimitive("1000.5"))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsIntervalBelowMin() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(199))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
        assertEquals(60000, a.durationMs)
        assertEquals(1000, a.intervalMs)
        assertEquals("auto", a.source)
    }

    @Test fun parseArgsIntervalAboveMax() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(10001))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsIntervalString() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive("1000"))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsIntervalBoolean() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(false))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsIntervalArray() {
        val a = TempCurveRules.parseArgs(JsonPrimitive(60000), JsonArray(listOf(JsonPrimitive(1000))), null)
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsIntervalDecimal() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000.5))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsIntervalDecimalString() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive("1000.5"))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsIntervalEqualsDuration() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(5000))
        assertEquals("ERROR: interval_ms 必须小于 duration_ms", a.error)
    }

    @Test fun parseArgsIntervalGreaterThanDuration() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(10000))
        assertEquals("ERROR: interval_ms 必须小于 duration_ms", a.error)
    }

    @Test fun parseArgsSourceAmbient() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000), JsonPrimitive("ambient"))
        assertEquals("ambient", a.source)
        assertNull(a.error)
    }

    @Test fun parseArgsSourceBattery() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000), JsonPrimitive("battery"))
        assertEquals("battery", a.source)
        assertNull(a.error)
    }

    @Test fun parseArgsSourceInvalidValue() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000), JsonPrimitive("thermal"))
        assertEquals("ERROR: source 需为 auto、ambient 或 battery", a.error)
    }

    @Test fun parseArgsSourceNonStringNumber() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000), JsonPrimitive(1))
        assertEquals("ERROR: source 需为 auto、ambient 或 battery", a.error)
    }

    @Test fun parseArgsSourceBoolean() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(1000), JsonPrimitive(true))
        assertEquals("ERROR: source 需为 auto、ambient 或 battery", a.error)
    }

    @Test fun parseArgsPriorityDurationBeforeInterval() {
        val a = parse(JsonPrimitive(4999), JsonPrimitive(199), JsonPrimitive("bad"))
        assertEquals("ERROR: duration_ms 需为 5000-600000 的整数", a.error)
    }

    @Test fun parseArgsPriorityIntervalRangeBeforeRelation() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(20000))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsPriorityIntervalRelationBeforeSource() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(5000), JsonPrimitive("bad"))
        assertEquals("ERROR: interval_ms 必须小于 duration_ms", a.error)
    }

    @Test fun parseArgsPriorityIntervalBeforeSource() {
        val a = parse(JsonPrimitive(60000), JsonPrimitive(199), JsonPrimitive("bad"))
        assertEquals("ERROR: interval_ms 需为 200-10000 的整数", a.error)
    }

    @Test fun parseArgsFailureKeepsDefaultFields() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(200), JsonPrimitive("bogus"))
        assertEquals(60000, a.durationMs)
        assertEquals(1000, a.intervalMs)
        assertEquals("auto", a.source)
        assertNotNull(a.error)
    }

    @Test fun parseArgsValidSourceRetainsOtherFields() {
        val a = parse(JsonPrimitive(5000), JsonPrimitive(200), JsonPrimitive("battery"))
        assertEquals(5000, a.durationMs)
        assertEquals(200, a.intervalMs)
        assertEquals("battery", a.source)
        assertNull(a.error)
    }

    /* ------------------------------ filtering --------------------------- */

    @Test fun filterNaNCelsius() {
        val list = samples(0L to 5.0, 1000L to 5.5, 1500L to Double.NaN, 2000L to 6.0, 3000L to 6.5)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(5, a.readings)
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
    }

    @Test fun filterPositiveInfinity() {
        val list = samples(0L to 5.0, 1000L to 5.5, 1500L to Double.POSITIVE_INFINITY, 2000L to 6.0, 3000L to 6.5)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
    }

    @Test fun filterNegativeInfinity() {
        val list = samples(0L to 5.0, 1000L to 5.5, 1500L to Double.NEGATIVE_INFINITY, 2000L to 6.0, 3000L to 6.5)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
    }

    @Test fun filterBelowMinTemp() {
        val list = samples(0L to 5.0, 1000L to -40.1, 2000L to 6.0, 3000L to 6.5, 4000L to 7.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
    }

    @Test fun filterAboveMaxTemp() {
        val list = samples(0L to 5.0, 1000L to 125.1, 2000L to 6.0, 3000L to 6.5, 4000L to 7.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
    }

    @Test fun acceptBoundaryTemps() {
        val list = samples(0L to -40.0, 1000L to 0.0, 2000L to 125.0, 3000L to 125.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(4, a.sampleCount)
        assertEquals(0, a.droppedSamples)
        assertEquals(-40.0, a.minCelsius, 1e-9)
        assertEquals(125.0, a.maxCelsius, 1e-9)
    }

    @Test fun filterOutOfOrderTimestamp() {
        val list = samples(0L to 5.0, 1000L to 5.5, 500L to 99.0, 2000L to 6.0, 3000L to 6.5)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
        assertEquals(6.5, a.lastCelsius, 1e-9)
    }

    @Test fun allowEqualTimestamps() {
        val list = samples(0L to 5.0, 1000L to 5.5, 1000L to 5.6, 2000L to 6.0, 3000L to 6.5)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(5, a.sampleCount)
        assertEquals(0, a.droppedSamples)
    }

    @Test fun filterCombinedCountsDropped() {
        val list = samples(
            0L to 5.0,
            500L to 5.1,
            500L to Double.NaN,
            400L to 5.2,
            1000L to 200.0,
            2000L to 6.0,
            3000L to 6.5,
        )
        val a = TempCurveRules.analyze(list)!!
        assertEquals(7, a.readings)
        assertEquals(4, a.sampleCount)
        assertEquals(3, a.droppedSamples)
    }

    @Test fun fewerThan4ReturnsNull() {
        val list = samples(0L to 5.0, 1500L to 5.5, 3000L to 6.0)
        assertNull(TempCurveRules.analyze(list))
    }

    @Test fun emptyReturnsNull() {
        assertNull(TempCurveRules.analyze(emptyList()))
    }

    @Test fun spanBelow2000ReturnsNull() {
        val list = samples(0L to 5.0, 500L to 5.2, 1000L to 5.4, 1500L to 5.6)
        assertNull(TempCurveRules.analyze(list))
    }

    @Test fun spanExactly2000Accepted() {
        val list = samples(0L to 5.0, 500L to 5.2, 1000L to 5.4, 2000L to 5.6)
        val a = TempCurveRules.analyze(list)
        assertNotNull(a)
        assertEquals(2000L, a!!.spanMs)
    }

    /* ----------------------------- linear fit --------------------------- */

    @Test fun perfectHeatingSlopeAndR2() {
        val a = TempCurveRules.analyze(linearSamples(0.0, 2.0, 120000L))!!
        assertEquals(5, a.sampleCount)
        assertEquals(2.0, a.slopeCPerMin, 1e-9)
        assertEquals(1.0, a.r2!!, 1e-9)
        assertEquals("linear", a.linearity)
        assertEquals(4.0, a.deltaCelsius, 1e-9)
        assertEquals("heating", a.verdict)
    }

    @Test fun perfectCoolingSlopeAndR2() {
        val a = TempCurveRules.analyze(linearSamples(10.0, -2.0, 120000L))!!
        assertEquals(-2.0, a.slopeCPerMin, 1e-9)
        assertEquals(1.0, a.r2!!, 1e-9)
        assertEquals("linear", a.linearity)
        assertEquals(-4.0, a.deltaCelsius, 1e-9)
        assertEquals("cooling", a.verdict)
    }

    @Test fun constantSequence() {
        val list = samples(0L to 5.0, 1000L to 5.0, 2000L to 5.0, 3000L to 5.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(0.0, a.slopeCPerMin, 1e-12)
        assertNull(a.r2)
        assertEquals("unknown", a.linearity)
        assertEquals("stable", a.verdict)
        assertNull(a.trendConsistencyPct)
        assertNull(a.halfDropMs)
        assertEquals(0.0, a.maxStepC, 1e-12)
        assertEquals(0.0, a.deltaCelsius, 1e-12)
    }

    @Test fun constantFractionalSequenceHasNullR2() {
        // 浮点累加残差会让 syy 变成极小正数，若只判 syy<=0 会错判成 r2=0.0 / linearity=noisy
        val list = samples(
            0L to 25.1,
            1000L to 25.1,
            2000L to 25.1,
            3000L to 25.1,
            4000L to 25.1,
            5000L to 25.1,
        )
        val a = TempCurveRules.analyze(list)!!
        assertEquals(0.0, a.slopeCPerMin, 0.0)
        assertNull(a.r2)
        assertEquals("unknown", a.linearity)
        assertEquals("stable", a.verdict)
        assertNull(a.trendConsistencyPct)
        assertNull(a.halfDropMs)
        assertEquals(0.0, a.maxStepC, 0.0)
        assertEquals(0.0, a.deltaCelsius, 0.0)
    }

    @Test fun linearHalfSlopeExact() {
        val a = TempCurveRules.analyze(linearSamples(20.0, 0.5, 240000L))!!
        assertEquals(0.5, a.slopeCPerMin, 1e-9)
        assertEquals(2.0, a.deltaCelsius, 1e-9)
    }

    @Test fun noisySequenceHasNoisyLinearity() {
        val list = samples(
            0L to 0.0,
            60000L to 1.0,
            120000L to 0.0,
            180000L to 1.0,
        )
        val a = TempCurveRules.analyze(list)!!
        assertEquals(0.2, a.r2!!, 1e-9)
        assertEquals("noisy", a.linearity)
    }

    @Test fun moderateSequenceHasModerateLinearity() {
        val list = samples(
            0L to 0.0,
            60000L to 1.0,
            120000L to 1.0,
            180000L to 1.0,
        )
        val a = TempCurveRules.analyze(list)!!
        assertEquals(0.6, a.r2!!, 1e-9)
        assertEquals("moderate", a.linearity)
    }

    @Test fun linearityLinearBoundary() {
        assertEquals("linear", TempCurveRules.linearityFor(0.8))
        assertEquals("moderate", TempCurveRules.linearityFor(0.799999))
    }

    @Test fun linearityModerateBoundary() {
        assertEquals("moderate", TempCurveRules.linearityFor(0.5))
        assertEquals("noisy", TempCurveRules.linearityFor(0.499999))
    }

    @Test fun linearityNullUnknown() {
        assertEquals("unknown", TempCurveRules.linearityFor(null))
        assertEquals("unknown", TempCurveRules.linearityFor(Double.NaN))
        assertEquals("unknown", TempCurveRules.linearityFor(Double.POSITIVE_INFINITY))
    }

    /* ------------------------------- verdict ---------------------------- */

    @Test fun verdictStableJustBelowThreshold() {
        assertEquals("stable", TempCurveRules.verdictFor(0.49, 0.0))
    }

    @Test fun verdictDeltaExactlyPlusHalf() {
        assertEquals("heating", TempCurveRules.verdictFor(0.5, 0.5))
    }

    @Test fun verdictDeltaExactlyMinusHalf() {
        assertEquals("cooling", TempCurveRules.verdictFor(-0.5, -0.5))
    }

    @Test fun verdictSlopeExactlyPlusThreshold() {
        assertEquals("heating", TempCurveRules.verdictFor(0.5, 0.05))
    }

    @Test fun verdictSlopeExactlyMinusThreshold() {
        assertEquals("cooling", TempCurveRules.verdictFor(-0.5, -0.05))
    }

    @Test fun verdictCoolingDeltaButPositiveSlopeIsFluctuating() {
        assertEquals("fluctuating", TempCurveRules.verdictFor(-1.0, 0.1))
    }

    @Test fun verdictHeatingDeltaButLowSlopeIsFluctuating() {
        assertEquals("fluctuating", TempCurveRules.verdictFor(1.0, 0.01))
    }

    @Test fun verdictStableTakesPrecedenceOverSlope() {
        assertEquals("stable", TempCurveRules.verdictFor(0.2, 5.0))
    }

    @Test fun verdictPositiveDeltaWithNegativeSlopeIsFluctuating() {
        assertEquals("fluctuating", TempCurveRules.verdictFor(1.0, -0.1))
    }

    @Test fun verdictNegativeDeltaWithTinyNegativeSlopeIsFluctuating() {
        assertEquals("fluctuating", TempCurveRules.verdictFor(-1.0, -0.01))
    }

    /* ----------------------------- halfDropMs --------------------------- */

    @Test fun halfDropCoolingMidTime() {
        val list = samples(0L to 10.0, 30000L to 9.0, 60000L to 8.0, 90000L to 7.0, 120000L to 6.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(60000L, a.halfDropMs)
    }

    @Test fun halfDropHeatingMidTime() {
        val a = TempCurveRules.analyze(linearSamples(0.0, 2.0, 120000L))!!
        assertEquals(60000L, a.halfDropMs)
    }

    @Test fun halfDropMidEqualsSampleValue() {
        val list = samples(0L to 10.0, 30000L to 9.0, 60000L to 8.0, 90000L to 7.0, 120000L to 6.0)
        val a = TempCurveRules.analyze(list)!!
        // 中点恰为 8.0，命中 i=2 的样本。
        assertEquals(60000L, a.halfDropMs)
    }

    @Test fun halfDropNullWhenDeltaBelowThreshold() {
        val list = samples(0L to 0.0, 1000L to 0.1, 2000L to 0.2, 3000L to 0.3, 4000L to 0.4)
        val a = TempCurveRules.analyze(list)!!
        assertNull(a.halfDropMs)
    }

    @Test fun halfDropNotNulWhenDeltaEqualsThreshold() {
        val list = samples(0L to 0.0, 15000L to 0.125, 30000L to 0.25, 45000L to 0.375, 60000L to 0.5)
        val a = TempCurveRules.analyze(list)!!
        assertNotNull(a.halfDropMs)
    }

    /* ------------------------- trendConsistencyPct ---------------------- */

    @Test fun trendConsistencyAllIncreasing() {
        val a = TempCurveRules.analyze(linearSamples(0.0, 1.0, 120000L))!!
        assertEquals(100.0, a.trendConsistencyPct!!, 1e-9)
    }

    @Test fun trendConsistencyAllDecreasing() {
        val a = TempCurveRules.analyze(linearSamples(10.0, -1.0, 120000L))!!
        assertEquals(100.0, a.trendConsistencyPct!!, 1e-9)
    }

    @Test fun trendConsistencyPullbackCounts() {
        val list = samples(0L to 0.0, 1000L to 1.0, 2000L to 2.0, 3000L to 1.0, 4000L to 3.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(75.0, a.trendConsistencyPct!!, 1e-9)
    }

    @Test fun trendConsistencyEqualStepsCount() {
        val list = samples(0L to 0.0, 1000L to 0.0, 2000L to 1.0, 3000L to 2.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(100.0, a.trendConsistencyPct!!, 1e-9)
    }

    @Test fun trendConsistencyDecreasingEqualStepsCount() {
        val list = samples(0L to 2.0, 1000L to 1.0, 2000L to 1.0, 3000L to 0.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(100.0, a.trendConsistencyPct!!, 1e-9)
    }

    @Test fun trendConsistencyDeltaZeroIsNull() {
        val list = samples(0L to 5.0, 1000L to 5.0, 2000L to 5.0, 3000L to 5.0)
        val a = TempCurveRules.analyze(list)!!
        assertNull(a.trendConsistencyPct)
    }

    @Test fun trendConsistencyMixedDecreasing() {
        val list = samples(0L to 2.0, 1000L to 1.0, 2000L to 2.0, 3000L to 0.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(200.0 / 3.0, a.trendConsistencyPct!!, 1e-9)
    }

    /* ------------------------------- stats ------------------------------ */

    @Test fun maxStepComputed() {
        val list = samples(0L to 0.0, 1000L to 0.0, 2000L to 5.0, 3000L to 4.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(5.0, a.maxStepC, 1e-9)
    }

    @Test fun minMaxMeanComputed() {
        val list = samples(0L to 0.0, 1000L to 0.0, 2000L to 5.0, 3000L to 4.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(0.0, a.minCelsius, 1e-9)
        assertEquals(5.0, a.maxCelsius, 1e-9)
        assertEquals(2.25, a.meanCelsius, 1e-9)
    }

    @Test fun effectiveRateHzComputed() {
        val list = samples(0L to 0.0, 1000L to 0.0, 2000L to 5.0, 3000L to 4.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(3 * 1000.0 / 3000.0, a.effectiveRateHz!!, 1e-9)
    }

    @Test fun spanMsComputed() {
        val list = samples(0L to 0.0, 1000L to 0.0, 2000L to 5.0, 5000L to 4.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(5000L, a.spanMs)
    }

    @Test fun droppedSamplesCounted() {
        val list = samples(0L to 0.0, 1000L to Double.NaN, 2000L to 5.0, 3000L to 4.0, 4000L to 4.0)
        val a = TempCurveRules.analyze(list)!!
        assertEquals(5, a.readings)
        assertEquals(4, a.sampleCount)
        assertEquals(1, a.droppedSamples)
    }

    /* ------------------------------- texts ------------------------------ */

    @Test fun verdictTextStable() {
        assertEquals(
            "读数基本稳定（首末变化 0.12°C，低于 0.5°C 稳定阈值）",
            TempCurveRules.verdictText("stable", 0.123, 0.0),
        )
    }

    @Test fun verdictTextCooling() {
        assertEquals(
            "检测到降温趋势：首末变化 -4.0°C，线性速率 -2.0 °C/分",
            TempCurveRules.verdictText("cooling", -4.0, -2.0),
        )
    }

    @Test fun verdictTextHeating() {
        assertEquals(
            "检测到升温趋势：首末变化 4.0°C，线性速率 2.0 °C/分",
            TempCurveRules.verdictText("heating", 4.0, 2.0),
        )
    }

    @Test fun verdictTextFluctuating() {
        assertEquals(
            "读数有波动但没有稳定趋势：首末变化 1.23°C，线性速率 0.46 °C/分",
            TempCurveRules.verdictText("fluctuating", 1.234, 0.456),
        )
    }

    @Test fun verdictTextUnknown() {
        assertEquals("未知", TempCurveRules.verdictText("other", 1.0, 1.0))
    }

    @Test fun sourceNoteAmbient() {
        assertEquals(
            "使用环境温度传感器读数（比电池温度更接近空气温度，但仍受机身发热影响）",
            TempCurveRules.sourceNote("ambient"),
        )
    }

    @Test fun sourceNoteBattery() {
        assertEquals(
            "使用电池温度读数：电池温度不等于空气温度，且手机自身发热会掩盖环境变化",
            TempCurveRules.sourceNote("battery"),
        )
    }

    @Test fun sourceNoteOtherIsEmpty() {
        assertEquals("", TempCurveRules.sourceNote("other"))
    }

    @Test fun guideStable() {
        assertEquals(
            "读数变化不明显：看降温/升温曲线请把手机放进目标环境后持续更久（如 2-5 分钟）再测；电池温度变化慢，短窗口可能看不出趋势",
            TempCurveRules.guide("stable", "ambient"),
        )
    }

    @Test fun guideCooling() {
        assertEquals(
            "把手机放在目标环境中保持不动、别充电别亮屏，趋势会更清晰",
            TempCurveRules.guide("cooling", "ambient"),
        )
    }

    @Test fun guideHeating() {
        assertEquals(
            "把手机放在目标环境中保持不动、别充电别亮屏，趋势会更清晰",
            TempCurveRules.guide("heating", "ambient"),
        )
    }

    @Test fun guideFluctuating() {
        assertEquals(
            "读数抖动多：避免边充电边测、避免手持（手温会加热手机），并适当加大采样间隔",
            TempCurveRules.guide("fluctuating", "ambient"),
        )
    }

    @Test fun guideBatteryAppendsNote() {
        val g = TempCurveRules.guide("cooling", "battery")
        assertTrue(g.endsWith("；当前为电池温度（不是空气温度），手机发热会掩盖环境变化"))
    }

    @Test fun guideAmbientDoesNotAppendBatteryNote() {
        val g = TempCurveRules.guide("cooling", "ambient")
        assertFalse(g.contains("当前为电池温度"))
    }

    @Test fun limitsSizeIs7() {
        assertEquals(7, TempCurveRules.LIMITS.size)
    }

    @Test fun limitsEachNonEmpty() {
        for (line in TempCurveRules.LIMITS) {
            assertTrue(line.isNotBlank())
        }
    }

    @Test fun limitsCoverKeyTopics() {
        val joined = TempCurveRules.LIMITS.joinToString(" ")
        assertTrue(joined.contains("环境温度传感器"))
        assertTrue(joined.contains("电池温度"))
        assertTrue(joined.contains("线性回归"))
        assertTrue(joined.contains("droppedSamples"))
        assertTrue(joined.contains("食品安全"))
    }

    /* ------------------------------- rounding --------------------------- */

    @Test fun round1Works() {
        assertEquals(1.2, TempCurveRules.round1(1.234), 1e-12)
    }

    @Test fun round2Works() {
        assertEquals(1.23, TempCurveRules.round2(1.234), 1e-12)
    }

    @Test fun round3Works() {
        assertEquals(1.234, TempCurveRules.round3(1.2344), 1e-12)
    }
}
