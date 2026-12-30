package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class TiltLevelRulesTest {

    /* ------------------------------ helpers ----------------------------- */

    private fun num(v: Double): JsonElement = JsonPrimitive(v)
    private fun int(v: Int): JsonElement = JsonPrimitive(v)
    private fun str(v: String): JsonElement = JsonPrimitive(v)
    private fun bool(v: Boolean): JsonElement = JsonPrimitive(v)

    private fun parse(
        action: JsonElement? = null,
        duration: JsonElement? = null,
        sample: JsonElement? = null,
        tolerance: JsonElement? = null,
        metal: JsonElement? = null,
    ): TiltLevelArgs = TiltLevelRules.parseArgs(action, duration, sample, tolerance, metal)

    private fun accelAtTilt(deg: Double): Triple<Double, Double, Double> {
        val r = Math.toRadians(deg)
        return Triple(0.0, 9.81 * sin(r), 9.81 * cos(r))
    }

    /* ----------------------------- parseArgs ---------------------------- */

    @Test fun parseArgsAllNullDefaults() {
        val a = parse()
        assertEquals("status", a.action)
        assertEquals(3000, a.durationMs)
        assertEquals(100, a.sampleMs)
        assertEquals(1.0, a.toleranceDeg, 0.0)
        assertEquals(15.0, a.metalThresholdPct, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsAllJsonNullDefaults() {
        val a = parse(JsonNull, JsonNull, JsonNull, JsonNull, JsonNull)
        assertEquals("status", a.action)
        assertEquals(3000, a.durationMs)
        assertEquals(100, a.sampleMs)
        assertEquals(1.0, a.toleranceDeg, 0.0)
        assertEquals(15.0, a.metalThresholdPct, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitStatus() {
        val a = parse(action = str("status"))
        assertEquals("status", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitMeasure() {
        val a = parse(action = str("measure"))
        assertEquals("measure", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitCalibrate() {
        val a = parse(action = str("calibrate"))
        assertEquals("calibrate", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsExplicitClear() {
        val a = parse(action = str("clear"))
        assertEquals("clear", a.action)
        assertNull(a.error)
    }

    @Test fun parseArgsActionCaseAndWhitespace() {
        assertEquals("measure", parse(action = str("  MEASURE  ")).action)
        assertEquals("calibrate", parse(action = str("Calibrate")).action)
        assertEquals("clear", parse(action = str(" CLEAR ")).action)
        assertEquals("status", parse(action = str(" STATUS ")).action)
    }

    @Test fun parseArgsActionInvalidString() {
        val a = parse(action = str("level"))
        assertEquals("ERROR: action 仅支持 status|measure|calibrate|clear", a.error)
        assertEquals("level", a.action)
    }

    @Test fun parseArgsActionEmptyString() {
        val a = parse(action = str("   "))
        assertEquals("ERROR: action 仅支持 status|measure|calibrate|clear", a.error)
        assertEquals("status", a.action)
    }

    @Test fun parseArgsActionNumberRejected() {
        val a = parse(action = int(1))
        assertEquals("ERROR: action 需为字符串 status|measure|calibrate|clear", a.error)
    }

    @Test fun parseArgsActionBooleanRejected() {
        val a = parse(action = bool(true))
        assertEquals("ERROR: action 需为字符串 status|measure|calibrate|clear", a.error)
    }

    @Test fun parseArgsActionArrayRejected() {
        val a = parse(action = JsonArray(emptyList()))
        assertEquals("ERROR: action 需为字符串 status|measure|calibrate|clear", a.error)
    }

    @Test fun parseArgsActionObjectRejected() {
        val a = parse(action = buildJsonObject { })
        assertEquals("ERROR: action 需为字符串 status|measure|calibrate|clear", a.error)
    }

    @Test fun parseArgsDurationBoundaries() {
        assertEquals(1000, parse(action = str("measure"), duration = int(1000)).durationMs)
        assertNull(parse(action = str("measure"), duration = int(1000)).error)
        assertEquals(30000, parse(action = str("measure"), duration = int(30000)).durationMs)
        assertNull(parse(action = str("measure"), duration = int(30000)).error)
    }

    @Test fun parseArgsDurationBelowMin() {
        val a = parse(duration = int(999))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
        assertEquals(3000, a.durationMs)
    }

    @Test fun parseArgsDurationAboveMax() {
        val a = parse(duration = int(30001))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationStringRejected() {
        val a = parse(duration = str("3000"))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationFractionRejected() {
        val a = parse(duration = num(3000.5))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationBooleanRejected() {
        val a = parse(duration = bool(false))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsDurationArrayRejected() {
        val a = parse(duration = JsonArray(emptyList()))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", a.error)
    }

    @Test fun parseArgsSampleBoundaries() {
        assertEquals(50, parse(action = str("measure"), sample = int(50)).sampleMs)
        assertNull(parse(action = str("measure"), sample = int(50)).error)
        assertEquals(1000, parse(action = str("measure"), sample = int(1000)).sampleMs)
        assertNull(parse(action = str("measure"), sample = int(1000)).error)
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

    @Test fun parseArgsToleranceBoundaries() {
        assertEquals(0.1, parse(tolerance = num(0.1)).toleranceDeg, 0.0)
        assertNull(parse(tolerance = num(0.1)).error)
        assertEquals(15.0, parse(tolerance = num(15.0)).toleranceDeg, 0.0)
        assertNull(parse(tolerance = num(15.0)).error)
    }

    @Test fun parseArgsToleranceBelowMin() {
        val a = parse(tolerance = num(0.09))
        assertEquals("ERROR: tolerance_deg 需为 0.1-15 的数", a.error)
        assertEquals(1.0, a.toleranceDeg, 0.0)
    }

    @Test fun parseArgsToleranceAboveMax() {
        val a = parse(tolerance = num(15.1))
        assertEquals("ERROR: tolerance_deg 需为 0.1-15 的数", a.error)
    }

    @Test fun parseArgsToleranceStringRejected() {
        val a = parse(tolerance = str("1.0"))
        assertEquals("ERROR: tolerance_deg 需为 0.1-15 的数", a.error)
    }

    @Test fun parseArgsToleranceBooleanRejected() {
        val a = parse(tolerance = bool(true))
        assertEquals("ERROR: tolerance_deg 需为 0.1-15 的数", a.error)
    }

    @Test fun parseArgsToleranceNonFiniteRejected() {
        assertEquals("ERROR: tolerance_deg 需为 0.1-15 的数", parse(tolerance = num(Double.NaN)).error)
        assertEquals("ERROR: tolerance_deg 需为 0.1-15 的数", parse(tolerance = num(Double.POSITIVE_INFINITY)).error)
    }

    @Test fun parseArgsMetalBoundaries() {
        assertEquals(1.0, parse(metal = num(1.0)).metalThresholdPct, 0.0)
        assertNull(parse(metal = num(1.0)).error)
        assertEquals(100.0, parse(metal = num(100.0)).metalThresholdPct, 0.0)
        assertNull(parse(metal = num(100.0)).error)
    }

    @Test fun parseArgsMetalBelowMin() {
        val a = parse(metal = num(0.9))
        assertEquals("ERROR: metal_threshold_pct 需为 1-100 的数", a.error)
        assertEquals(15.0, a.metalThresholdPct, 0.0)
    }

    @Test fun parseArgsMetalAboveMax() {
        val a = parse(metal = num(100.1))
        assertEquals("ERROR: metal_threshold_pct 需为 1-100 的数", a.error)
    }

    @Test fun parseArgsMetalStringRejected() {
        val a = parse(metal = str("15"))
        assertEquals("ERROR: metal_threshold_pct 需为 1-100 的数", a.error)
    }

    @Test fun parseArgsMetalBooleanRejected() {
        val a = parse(metal = bool(false))
        assertEquals("ERROR: metal_threshold_pct 需为 1-100 的数", a.error)
    }

    @Test fun parseArgsExplicitNullsTreatedAsMissing() {
        val a = parse(action = str("measure"), duration = JsonNull, sample = JsonNull, tolerance = JsonNull, metal = JsonNull)
        assertEquals("measure", a.action)
        assertEquals(3000, a.durationMs)
        assertEquals(100, a.sampleMs)
        assertEquals(1.0, a.toleranceDeg, 0.0)
        assertEquals(15.0, a.metalThresholdPct, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsCalibrateRejectsDuration() {
        val a = parse(action = str("calibrate"), duration = int(3000))
        assertEquals("ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure", a.error)
    }

    @Test fun parseArgsCalibrateRejectsSample() {
        val a = parse(action = str("calibrate"), sample = int(100))
        assertEquals("ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure", a.error)
    }

    @Test fun parseArgsCalibrateRejectsTolerance() {
        val a = parse(action = str("calibrate"), tolerance = num(1.0))
        assertEquals("ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure", a.error)
    }

    @Test fun parseArgsCalibrateRejectsMetal() {
        val a = parse(action = str("calibrate"), metal = num(15.0))
        assertEquals("ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure", a.error)
    }

    @Test fun parseArgsClearRejectsAnyOption() {
        assertEquals(
            "ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure",
            parse(action = str("clear"), duration = int(3000)).error,
        )
        assertEquals(
            "ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure",
            parse(action = str("clear"), sample = int(100)).error,
        )
        assertEquals(
            "ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure",
            parse(action = str("clear"), tolerance = num(1.0)).error,
        )
        assertEquals(
            "ERROR: duration_ms/sample_ms/tolerance_deg/metal_threshold_pct 仅支持 action=status|measure",
            parse(action = str("clear"), metal = num(15.0)).error,
        )
    }

    @Test fun parseArgsStatusRejectsDurationAndSample() {
        assertEquals(
            "ERROR: duration_ms/sample_ms 仅支持 action=measure",
            parse(action = str("status"), duration = int(3000)).error,
        )
        assertEquals(
            "ERROR: duration_ms/sample_ms 仅支持 action=measure",
            parse(action = str("status"), sample = int(100)).error,
        )
    }

    @Test fun parseArgsStatusAcceptsToleranceAndMetal() {
        val a = parse(action = str("status"), tolerance = num(2.5), metal = num(20.0))
        assertEquals(2.5, a.toleranceDeg, 0.0)
        assertEquals(20.0, a.metalThresholdPct, 0.0)
        assertNull(a.error)
    }

    @Test fun parseArgsMeasureAcceptsAllOptions() {
        val a = parse(
            action = str("measure"),
            duration = int(5000),
            sample = int(200),
            tolerance = num(2.5),
            metal = num(20.0),
        )
        assertEquals("measure", a.action)
        assertEquals(5000, a.durationMs)
        assertEquals(200, a.sampleMs)
        assertEquals(2.5, a.toleranceDeg, 0.0)
        assertEquals(20.0, a.metalThresholdPct, 0.0)
        assertNull(a.error)
    }

    /* ------------------------------ computeTilt ------------------------- */

    @Test fun computeTiltScreenUpLevel() {
        val t = TiltLevelRules.computeTilt(0.0, 0.0, 9.81)
        assertNotNull(t)
        assertEquals(0.0, t!!.tiltDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(0.0, t.rollDeg, 1e-6)
        assertNull(t.lowSideDeg)
    }

    @Test fun computeTiltStandingTopUp() {
        val t = TiltLevelRules.computeTilt(0.0, 9.81, 0.0)!!
        assertEquals(90.0, t.tiltDeg, 1e-6)
        assertEquals(90.0, t.pitchDeg, 1e-6)
        assertEquals(0.0, t.rollDeg, 1e-6)
        assertEquals(270.0, t.lowSideDeg!!, 1e-6)
    }

    @Test fun computeTiltTopRaised30() {
        val r = Math.toRadians(30.0)
        val t = TiltLevelRules.computeTilt(0.0, 9.81 * sin(r), 9.81 * cos(r))!!
        assertEquals(30.0, t.tiltDeg, 1e-6)
        assertEquals(30.0, t.pitchDeg, 1e-6)
        assertEquals(0.0, t.rollDeg, 1e-6)
        assertEquals(270.0, t.lowSideDeg!!, 1e-6)
    }

    @Test fun computeTiltRightRaised30() {
        val r = Math.toRadians(30.0)
        val t = TiltLevelRules.computeTilt(9.81 * sin(r), 0.0, 9.81 * cos(r))!!
        assertEquals(30.0, t.tiltDeg, 1e-6)
        assertEquals(30.0, t.rollDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(180.0, t.lowSideDeg!!, 1e-6)
    }

    @Test fun computeTiltRightSideUp90() {
        val t = TiltLevelRules.computeTilt(9.81, 0.0, 0.0)!!
        assertEquals(90.0, t.tiltDeg, 1e-6)
        assertEquals(90.0, t.rollDeg, 1e-6)
        assertEquals(180.0, t.lowSideDeg!!, 1e-6)
    }

    @Test fun computeTiltScreenDown() {
        val t = TiltLevelRules.computeTilt(0.0, 0.0, -9.81)!!
        assertEquals(180.0, t.tiltDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(0.0, t.rollDeg, 1e-6)
        assertNull(t.lowSideDeg)
    }

    @Test fun computeTiltNormBelowMinimumReturnsNull() {
        assertNull(TiltLevelRules.computeTilt(0.0, 0.0, 0.99))
        assertNull(TiltLevelRules.computeTilt(0.0, 0.0, 0.0))
    }

    @Test fun computeTiltNonFiniteReturnsNull() {
        assertNull(TiltLevelRules.computeTilt(Double.NaN, 0.0, 9.81))
        assertNull(TiltLevelRules.computeTilt(0.0, Double.POSITIVE_INFINITY, 9.81))
        assertNull(TiltLevelRules.computeTilt(0.0, 0.0, Double.NEGATIVE_INFINITY))
    }

    @Test fun computeTiltMixed45() {
        val t = TiltLevelRules.computeTilt(1.0, 0.0, 1.0)!!
        assertEquals(45.0, t.tiltDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(45.0, t.rollDeg, 1e-6)
        assertEquals(180.0, t.lowSideDeg!!, 1e-6)
    }

    /* ------------------------------ classify ---------------------------- */

    @Test fun classifyTiltWithinTolerance() {
        assertEquals("level", TiltLevelRules.classifyTilt(0.5, 1.0))
        assertEquals("level", TiltLevelRules.classifyTilt(1.0, 1.0))
    }

    @Test fun classifyTiltBeyondTolerance() {
        assertEquals("tilted", TiltLevelRules.classifyTilt(1.0001, 1.0))
        assertEquals("tilted", TiltLevelRules.classifyTilt(5.0, 1.0))
    }

    /* --------------------------- fieldMagnitude ------------------------- */

    @Test fun fieldMagnitudeNormal() {
        val m = TiltLevelRules.fieldMagnitude(30.0, 0.0, 20.0)!!
        assertEquals(sqrt(1300.0), m, 1e-3)
    }

    @Test fun fieldMagnitudeZeroOrNegativeZeroReturnsNull() {
        assertNull(TiltLevelRules.fieldMagnitude(0.0, 0.0, 0.0))
        assertNull(TiltLevelRules.fieldMagnitude(-0.0, 0.0, 0.0))
    }

    @Test fun fieldMagnitudeNonFiniteReturnsNull() {
        assertNull(TiltLevelRules.fieldMagnitude(Double.NaN, 1.0, 1.0))
        assertNull(TiltLevelRules.fieldMagnitude(1.0, Double.POSITIVE_INFINITY, 1.0))
    }

    /* --------------------------- baseline codec ------------------------- */

    @Test fun encodeDecodeBaselineRoundTripKeepsRawValue() {
        val encoded = TiltLevelRules.encodeBaseline(47.123456789, 1700000000000L)
        val decoded = TiltLevelRules.decodeBaseline(encoded)!!
        assertEquals(47.123456789, decoded.baselineUt, 0.0)
        assertEquals(1700000000000L, decoded.calibratedAtMs)
    }

    @Test fun decodeBaselineRejectsStringUt() {
        val el = buildJsonObject {
            put("baselineUt", "47.0")
            put("calibratedAtMs", 1000L)
        }
        assertNull(TiltLevelRules.decodeBaseline(el))
    }

    @Test fun decodeBaselineRejectsMissingTimestamp() {
        val el = buildJsonObject { put("baselineUt", 47.0) }
        assertNull(TiltLevelRules.decodeBaseline(el))
    }

    @Test fun decodeBaselineRejectsFractionalTimestamp() {
        val el = buildJsonObject {
            put("baselineUt", 47.0)
            put("calibratedAtMs", 1000.5)
        }
        assertNull(TiltLevelRules.decodeBaseline(el))
    }

    @Test fun decodeBaselineRejectsNonPositiveUt() {
        assertNull(
            TiltLevelRules.decodeBaseline(
                buildJsonObject {
                    put("baselineUt", 0.0)
                    put("calibratedAtMs", 1000L)
                },
            ),
        )
        assertNull(
            TiltLevelRules.decodeBaseline(
                buildJsonObject {
                    put("baselineUt", -5.0)
                    put("calibratedAtMs", 1000L)
                },
            ),
        )
    }

    @Test fun decodeBaselineRejectsWrongShapes() {
        assertNull(TiltLevelRules.decodeBaseline(null))
        assertNull(TiltLevelRules.decodeBaseline(JsonNull))
        assertNull(TiltLevelRules.decodeBaseline(JsonArray(emptyList())))
        assertNull(TiltLevelRules.decodeBaseline(JsonPrimitive("{}")))
    }

    /* ----------------------------- metalDelta --------------------------- */

    @Test fun metalDeltaEqualThresholdIsDisturbed() {
        val d = TiltLevelRules.metalDelta(115.0, 100.0, 15.0)!!
        assertEquals(15.0, d.deltaUt, 1e-9)
        assertEquals(15.0, d.deltaPct, 1e-9)
        assertTrue(d.disturbed)
    }

    @Test fun metalDeltaSignedOffsets() {
        val up = TiltLevelRules.metalDelta(120.0, 100.0, 15.0)!!
        assertEquals(20.0, up.deltaPct, 1e-9)
        assertTrue(up.disturbed)
        val down = TiltLevelRules.metalDelta(70.0, 100.0, 15.0)!!
        assertEquals(-30.0, down.deltaPct, 1e-9)
        assertTrue(down.disturbed)
        val small = TiltLevelRules.metalDelta(90.0, 100.0, 15.0)!!
        assertEquals(-10.0, small.deltaPct, 1e-9)
        assertFalse(small.disturbed)
    }

    @Test fun metalDeltaInvalidBaselineOrFieldReturnsNull() {
        assertNull(TiltLevelRules.metalDelta(50.0, 0.0, 15.0))
        assertNull(TiltLevelRules.metalDelta(50.0, -1.0, 15.0))
        assertNull(TiltLevelRules.metalDelta(-1.0, 50.0, 15.0))
    }

    @Test fun metalDeltaNonFiniteReturnsNull() {
        assertNull(TiltLevelRules.metalDelta(Double.NaN, 50.0, 15.0))
        assertNull(TiltLevelRules.metalDelta(50.0, Double.POSITIVE_INFINITY, 15.0))
        assertNull(TiltLevelRules.metalDelta(50.0, 50.0, Double.NaN))
    }

    /* ------------------------------ rounding ---------------------------- */

    @Test fun roundingNegativeZeroNormalized() {
        val r1 = TiltLevelRules.round1(-0.0)
        assertEquals(0.0, r1, 0.0)
        assertTrue(1.0 / r1 > 0.0)
        val r2 = TiltLevelRules.round2(-0.0)
        assertEquals(0.0, r2, 0.0)
        assertTrue(1.0 / r2 > 0.0)
        val r3 = TiltLevelRules.round3(-0.0)
        assertEquals(0.0, r3, 0.0)
        assertTrue(1.0 / r3 > 0.0)
    }

    @Test fun roundingValues() {
        assertEquals(12.3, TiltLevelRules.round1(12.34), 0.0)
        assertEquals(12.35, TiltLevelRules.round2(12.345), 0.0)
        assertEquals(1.235, TiltLevelRules.round3(1.2345), 0.0)
    }

    @Test fun roundSideWrapsAt360() {
        assertEquals(0.0, TiltLevelRules.roundSide(359.98), 0.0)
        assertEquals(359.9, TiltLevelRules.roundSide(359.94), 0.0)
    }

    /* ------------------------------ TiltStats --------------------------- */

    @Test fun statsInitialValues() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        assertEquals(0, s.ticks)
        assertEquals(0, s.tiltSamples)
        assertEquals(0, s.magSamples)
        assertEquals(0, s.levelSamples)
        assertEquals(0, s.disturbedSamples)
        assertNull(s.minTiltDeg)
        assertNull(s.maxTiltDeg)
        assertNull(s.minFieldUt)
        assertNull(s.maxFieldUt)
        assertNull(s.meanTiltDeg)
        assertNull(s.stdTiltDeg)
        assertNull(s.meanPitchDeg)
        assertNull(s.meanRollDeg)
        assertNull(s.levelRatio)
        assertNull(s.meanFieldUt)
        assertNull(s.peakMetalDeltaPct)
        assertNull(s.peakMetalDeltaUt)
        assertNull(s.metalDisturbed)
    }

    @Test fun statsTicksOnlyIncrementOnRecord() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        assertEquals(0, s.ticks)
        s.record(null, null, null, null, null, null)
        assertEquals(1, s.ticks)
        s.record(0.0, 0.0, 9.81, null, null, null)
        assertEquals(2, s.ticks)
        assertEquals(1, s.tiltSamples)
    }

    @Test fun statsInvalidSamplesNotCounted() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        s.record(0.0, 0.0, 0.5, 0.0, 0.0, 0.0)
        s.record(Double.NaN, 0.0, 9.81, 0.0, 0.0, 0.0)
        s.record(0.0, 0.0, 9.81, null, null, null)
        assertEquals(3, s.ticks)
        assertEquals(1, s.tiltSamples)
        assertEquals(0, s.magSamples)
        assertNull(s.minFieldUt)
    }

    @Test fun statsMeanAndStdForTwoSamples() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        val a0 = accelAtTilt(0.0)
        val a2 = accelAtTilt(2.0)
        s.record(a0.first, a0.second, a0.third, null, null, null)
        s.record(a2.first, a2.second, a2.third, null, null, null)
        assertEquals(2, s.tiltSamples)
        assertEquals(1.0, s.meanTiltDeg!!, 1e-9)
        assertEquals(1.0, s.stdTiltDeg!!, 1e-9)
        assertEquals(0.0, s.minTiltDeg!!, 1e-9)
        assertEquals(2.0, s.maxTiltDeg!!, 1e-9)
    }

    @Test fun statsSingleSampleStdIsZero() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        val a = accelAtTilt(3.0)
        s.record(a.first, a.second, a.third, null, null, null)
        assertEquals(0.0, s.stdTiltDeg!!, 1e-12)
    }

    @Test fun statsLevelSamplesAndRatio() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        val a0 = accelAtTilt(0.0)
        val a2 = accelAtTilt(2.0)
        s.record(a0.first, a0.second, a0.third, null, null, null)
        s.record(a2.first, a2.second, a2.third, null, null, null)
        assertEquals(1, s.levelSamples)
        assertEquals(0.5, s.levelRatio!!, 1e-12)
    }

    @Test fun statsPitchAndRollMeans() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        val r = Math.toRadians(30.0)
        s.record(9.81 * sin(r), 0.0, 9.81 * cos(r), null, null, null)
        assertEquals(0.0, s.meanPitchDeg!!, 1e-9)
        assertEquals(30.0, s.meanRollDeg!!, 1e-9)
    }

    @Test fun statsFieldMinMaxMean() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        s.record(null, null, null, 30.0, 0.0, 20.0)
        s.record(null, null, null, 0.0, 0.0, 50.0)
        assertEquals(2, s.magSamples)
        assertEquals(sqrt(1300.0), s.minFieldUt!!, 1e-9)
        assertEquals(50.0, s.maxFieldUt!!, 1e-9)
        assertEquals((sqrt(1300.0) + 50.0) / 2.0, s.meanFieldUt!!, 1e-9)
    }

    @Test fun statsNoBaselinePeakAndDisturbedNull() {
        val s = TiltLevelRules.TiltStats(1.0, null, 15.0)
        s.record(null, null, null, 0.0, 0.0, 50.0)
        assertNull(s.peakMetalDeltaPct)
        assertNull(s.peakMetalDeltaUt)
        assertNull(s.metalDisturbed)
    }

    @Test fun statsBaselineButNoMagSamplesMetalDisturbedNull() {
        val s = TiltLevelRules.TiltStats(1.0, 50.0, 15.0)
        s.record(0.0, 0.0, 9.81, null, null, null)
        assertNull(s.metalDisturbed)
        assertNull(s.peakMetalDeltaPct)
    }

    @Test fun statsPeakTakesSignedMaxAbsAndTieKeepsFirst() {
        val s = TiltLevelRules.TiltStats(1.0, 100.0, 10.0)
        s.record(null, null, null, 0.0, 0.0, 120.0)
        s.record(null, null, null, 0.0, 0.0, 80.0)
        assertEquals(20.0, s.peakMetalDeltaPct!!, 1e-9)
        assertEquals(20.0, s.peakMetalDeltaUt!!, 1e-9)
        assertEquals(2, s.disturbedSamples)
        assertEquals(true, s.metalDisturbed)
    }

    @Test fun statsPeakPrefersLargerAbsAndCountsDisturbed() {
        val s = TiltLevelRules.TiltStats(1.0, 100.0, 10.0)
        s.record(null, null, null, 0.0, 0.0, 110.0)
        s.record(null, null, null, 0.0, 0.0, 70.0)
        assertEquals(-30.0, s.peakMetalDeltaPct!!, 1e-9)
        assertEquals(-30.0, s.peakMetalDeltaUt!!, 1e-9)
        assertEquals(2, s.disturbedSamples)
        assertEquals(true, s.metalDisturbed)
    }

    @Test fun statsUndisturbedBaseline() {
        val s = TiltLevelRules.TiltStats(1.0, 100.0, 15.0)
        s.record(null, null, null, 0.0, 0.0, 110.0)
        assertEquals(0, s.disturbedSamples)
        assertEquals(false, s.metalDisturbed)
        assertEquals(10.0, s.peakMetalDeltaPct!!, 1e-9)
    }

    /* --------------------------- limits / guide ------------------------- */

    @Test fun limitsExactlySeven() {
        assertEquals(7, TiltLevelRules.limits().size)
        assertEquals(7, TiltLevelRules.LIMITS.size)
    }

    @Test fun limitsContent() {
        val l = TiltLevelRules.limits()
        assertTrue(l[0].contains("|a| < 1.0 m/s²"))
        assertTrue(l[1].contains("tiltDeg"))
        assertTrue(l[2].contains("tolerance_deg"))
        assertTrue(l[3].contains("不是后台常驻监听"))
        assertTrue(l[4].contains("tilt_level/magnet_baseline"))
        assertTrue(l[5].contains("metal_threshold_pct"))
        assertTrue(l[6].contains("stdTiltDeg"))
    }

    @Test fun guideStatusVariants() {
        assertEquals(
            "当前已水平（tiltDeg 不超过 tolerance_deg）；磁场总量相对基线偏移未达到 metal_threshold_pct，未发现明显扰动；status 只反映调用瞬间读数。",
            TiltLevelRules.guideStatus("level", true, true, false),
        )
        assertTrue(TiltLevelRules.guideStatus("tilted", true, true, true).contains("当前未水平"))
        assertTrue(TiltLevelRules.guideStatus("level", false, false, null).contains("没有有效磁力计读数"))
        assertTrue(TiltLevelRules.guideStatus("level", true, false, null).contains("尚无磁力计基线"))
    }

    @Test fun guideMeasureVariants() {
        assertEquals(
            "窗口内没有有效加速度计样本：请确认设备有加速度计并保持机身平稳后重试。",
            TiltLevelRules.guideMeasure(0, 0, null, null),
        )
        assertTrue(TiltLevelRules.guideMeasure(2, 0, 0.5, null).contains("水平样本占比 0.5"))
        assertTrue(TiltLevelRules.guideMeasure(2, 0, 0.5, null).contains("没有有效磁力计读数"))
        assertTrue(TiltLevelRules.guideMeasure(2, 3, 0.5, null).contains("尚无基线"))
        assertTrue(TiltLevelRules.guideMeasure(2, 3, 0.5, true).contains("检测到相对基线超出"))
        assertTrue(TiltLevelRules.guideMeasure(2, 3, 0.5, false).contains("均未超出金属扰动阈值"))
    }

    @Test fun guideCalibrateAndClear() {
        assertTrue(TiltLevelRules.guideCalibrate(47.126).contains("47.13 µT"))
        assertTrue(TiltLevelRules.guideClear(true).contains("已删除磁力计基线"))
        assertTrue(TiltLevelRules.guideClear(false).contains("当前没有已保存的磁力计基线"))
    }

    @Test fun parseArgsDecimalLiteralRejectedForIntegerParams() {
        val d = parse(action = str("measure"), duration = num(3000.0))
        assertEquals("ERROR: duration_ms 需为 1000-30000 的整数", d.error)
        assertEquals(3000, d.durationMs)
        val s = parse(action = str("measure"), sample = num(100.0))
        assertEquals("ERROR: sample_ms 需为 50-1000 的整数", s.error)
        assertEquals(100, s.sampleMs)
    }

    @Test fun parseArgsCalibrateAndClearAcceptExplicitJsonNull() {
        val c = parse(action = str("calibrate"), duration = JsonNull, sample = JsonNull, tolerance = JsonNull, metal = JsonNull)
        assertNull(c.error)
        assertEquals("calibrate", c.action)
        val x = parse(action = str("clear"), duration = JsonNull, sample = JsonNull, tolerance = JsonNull, metal = JsonNull)
        assertNull(x.error)
        assertEquals("clear", x.action)
    }

    @Test fun computeTiltAcceptsExactMinimumNorm() {
        val t = TiltLevelRules.computeTilt(0.0, 0.0, 1.0)
        assertNotNull(t)
        assertEquals(0.0, t!!.tiltDeg, 1e-6)
        assertNull(t.lowSideDeg)
        assertNull(TiltLevelRules.computeTilt(0.0, 0.0, 0.999999999))
    }

    @Test fun computeTiltLowSideDirectionsForNegativeAxes() {
        val rightLow = TiltLevelRules.computeTilt(-9.81, 0.0, 0.0)!!
        assertEquals(-90.0, rightLow.rollDeg, 1e-6)
        assertEquals(0.0, rightLow.lowSideDeg!!, 1e-6)
        val topLow = TiltLevelRules.computeTilt(0.0, -9.81, 0.0)!!
        assertEquals(-90.0, topLow.pitchDeg, 1e-6)
        assertEquals(90.0, topLow.lowSideDeg!!, 1e-6)
    }

    @Test fun constantsValues() {
        assertEquals("status", TiltLevelRules.ACTION_STATUS)
        assertEquals("measure", TiltLevelRules.ACTION_MEASURE)
        assertEquals("calibrate", TiltLevelRules.ACTION_CALIBRATE)
        assertEquals("clear", TiltLevelRules.ACTION_CLEAR)
        assertEquals("tilt_level", TiltLevelRules.KV_NAMESPACE)
        assertEquals("magnet_baseline", TiltLevelRules.KV_KEY_BASELINE)
        assertEquals(3000, TiltLevelRules.DEFAULT_DURATION_MS)
        assertEquals(1000..30000, TiltLevelRules.DURATION_MS_RANGE)
        assertEquals(100, TiltLevelRules.DEFAULT_SAMPLE_MS)
        assertEquals(50..1000, TiltLevelRules.SAMPLE_MS_RANGE)
        assertEquals(1.0, TiltLevelRules.DEFAULT_TOLERANCE_DEG, 0.0)
        assertEquals(0.1..15.0, TiltLevelRules.TOLERANCE_DEG_RANGE)
        assertEquals(15.0, TiltLevelRules.DEFAULT_METAL_THRESHOLD_PCT, 0.0)
        assertEquals(1.0..100.0, TiltLevelRules.METAL_THRESHOLD_PCT_RANGE)
        assertEquals(1.0, TiltLevelRules.MIN_ACCEL_NORM, 0.0)
        assertEquals("level", TiltLevelRules.LEVEL)
        assertEquals("tilted", TiltLevelRules.TILTED)
    }
}
