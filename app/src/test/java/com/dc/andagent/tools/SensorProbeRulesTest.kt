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
import kotlin.math.sqrt

class SensorProbeRulesTest {

    private val g = 9.81

    /* ------------------------------ tilt -------------------------------- */

    @Test fun tiltFlatOnBack() {
        val t = SensorProbeRules.tiltFromGravity(0.0, 0.0, g)!!
        assertEquals(0.0, t.rollDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(0.0, t.tiltDeg, 1e-6)
        assertEquals(0.0, t.bubbleX, 1e-9)
        assertEquals(0.0, t.bubbleY, 1e-9)
        assertEquals(g, t.gMagnitude, 1e-6)
    }

    @Test fun tiltXAxis90() {
        val t = SensorProbeRules.tiltFromGravity(g, 0.0, 0.0)!!
        assertEquals(90.0, t.rollDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(90.0, t.tiltDeg, 1e-6)
        assertEquals(1.0, t.bubbleX, 1e-9)
        assertEquals(0.0, t.bubbleY, 1e-9)
    }

    @Test fun tiltXZPlane45() {
        val c = g / sqrt(2.0)
        val t = SensorProbeRules.tiltFromGravity(c, 0.0, c)!!
        assertEquals(45.0, t.tiltDeg, 1e-6)
        assertEquals(45.0, t.rollDeg, 1e-6)
        assertEquals(0.0, t.pitchDeg, 1e-6)
        assertEquals(1.0 / sqrt(2.0), t.bubbleX, 1e-9)
    }

    @Test fun tiltPositiveYPitchPositive() {
        val c = g / sqrt(2.0)
        val t = SensorProbeRules.tiltFromGravity(0.0, c, c)!!
        assertEquals(45.0, t.pitchDeg, 1e-6)
        assertEquals(0.0, t.rollDeg, 1e-6)
        assertTrue(t.bubbleY > 0.0)
    }

    @Test fun tiltUpsideDown180() {
        val t = SensorProbeRules.tiltFromGravity(0.0, 0.0, -g)!!
        assertEquals(180.0, t.tiltDeg, 1e-6)
    }

    @Test fun tiltNegativeSigns() {
        val c = g / sqrt(2.0)
        val px = SensorProbeRules.tiltFromGravity(c, 0.0, c)!!
        val nx = SensorProbeRules.tiltFromGravity(-c, 0.0, c)!!
        assertEquals(-px.rollDeg, nx.rollDeg, 1e-6)
        assertEquals(-px.bubbleX, nx.bubbleX, 1e-9)
        val py = SensorProbeRules.tiltFromGravity(0.0, c, c)!!
        val ny = SensorProbeRules.tiltFromGravity(0.0, -c, c)!!
        assertEquals(-py.pitchDeg, ny.pitchDeg, 1e-6)
        assertEquals(-py.bubbleY, ny.bubbleY, 1e-9)
    }

    @Test fun tiltBubbleIsNormalizedComponent() {
        val t = SensorProbeRules.tiltFromGravity(3.0, 4.0, 12.0)!!
        val m = sqrt(3.0 * 3.0 + 4.0 * 4.0 + 12.0 * 12.0)
        assertEquals(3.0 / m, t.bubbleX, 1e-9)
        assertEquals(4.0 / m, t.bubbleY, 1e-9)
    }

    @Test fun tiltInvalidMagnitude() {
        assertNull(SensorProbeRules.tiltFromGravity(0.1, 0.0, 0.0))
        assertNull(SensorProbeRules.tiltFromGravity(100.0, 0.0, 0.0))
        assertNull(SensorProbeRules.tiltFromGravity(0.0, 0.0, 0.0))
    }

    @Test fun tiltNaNOrInfinite() {
        assertNull(SensorProbeRules.tiltFromGravity(Double.NaN, 0.0, g))
        assertNull(SensorProbeRules.tiltFromGravity(0.0, Double.NaN, g))
        assertNull(SensorProbeRules.tiltFromGravity(0.0, 0.0, Double.NaN))
        assertNull(SensorProbeRules.tiltFromGravity(Double.POSITIVE_INFINITY, 0.0, g))
        assertNull(SensorProbeRules.tiltFromGravity(0.0, 0.0, Double.NEGATIVE_INFINITY))
    }

    @Test fun tiltBoundaryMagnitude() {
        assertNotNull(SensorProbeRules.tiltFromGravity(0.5, 0.0, 0.0))
        assertNotNull(SensorProbeRules.tiltFromGravity(60.0, 0.0, 0.0))
        assertNull(SensorProbeRules.tiltFromGravity(60.001, 0.0, 0.0))
    }

    /* --------------------- directionSpreadDeg --------------------------- */

    @Test fun directionSpreadEmpty() {
        assertNull(SensorProbeRules.directionSpreadDeg(emptyList()))
    }

    @Test fun directionSpreadSkipsInvalidSamples() {
        val bad = listOf(
            doubleArrayOf(Double.NaN, 0.0, 9.8),
            doubleArrayOf(0.0, 0.0, Double.POSITIVE_INFINITY),
            doubleArrayOf(1.0, 2.0),
            doubleArrayOf(0.0, 0.0, 0.0),
            doubleArrayOf(0.0, 0.0, 100.0),
        )
        assertNull(SensorProbeRules.directionSpreadDeg(bad))
    }

    @Test fun directionSpreadAnyInvalidSamplePoisonsWindow() {
        // 混合越界样本时整窗不可信（返回 null），不得只用正常样本算抖动
        assertNull(
            SensorProbeRules.directionSpreadDeg(
                listOf(
                    doubleArrayOf(0.0, 0.0, 9.8),
                    doubleArrayOf(Double.NaN, 0.0, 9.8),
                    doubleArrayOf(0.0, 0.0, 9.8),
                ),
            ),
        )
        assertNull(
            SensorProbeRules.directionSpreadDeg(
                listOf(
                    doubleArrayOf(0.0, 0.0, 9.8),
                    doubleArrayOf(0.0, 0.0, 0.0),
                    doubleArrayOf(0.0, 0.0, 9.8),
                ),
            ),
        )
    }

    @Test fun gravitySampleValidBoundaries() {
        assertTrue(SensorProbeRules.gravitySampleValid(doubleArrayOf(0.0, 0.0, 9.8)))
        assertTrue(SensorProbeRules.gravitySampleValid(doubleArrayOf(0.5, 0.0, 0.0)))
        assertTrue(SensorProbeRules.gravitySampleValid(doubleArrayOf(60.0, 0.0, 0.0)))
        assertFalse(SensorProbeRules.gravitySampleValid(doubleArrayOf(60.001, 0.0, 0.0)))
        assertFalse(SensorProbeRules.gravitySampleValid(doubleArrayOf(0.0, 0.0, 0.0)))
        assertFalse(SensorProbeRules.gravitySampleValid(doubleArrayOf(Double.NaN, 0.0, 9.8)))
        assertFalse(SensorProbeRules.gravitySampleValid(doubleArrayOf(0.0, Double.POSITIVE_INFINITY, 9.8)))
        assertFalse(SensorProbeRules.gravitySampleValid(doubleArrayOf(1.0, 2.0)))
    }

    /** 回归：极端反向样本（±70 m/s²）被丢弃后均值恰好朝 +z，绝不能被判水平。 */
    @Test fun windowMixedOutOfRangeSamplesIsImplausible() {
        val samples = listOf(
            doubleArrayOf(70.0, 0.0, 9.8),
            doubleArrayOf(-70.0, 0.0, 9.8),
            doubleArrayOf(0.0, 0.0, 9.8),
        )
        val spread = SensorProbeRules.directionSpreadDeg(samples)
        assertNull(spread)
        val anomalous = spread == null
        val mean = SensorProbeRules.meanVector(samples)!!
        val tilt = SensorProbeRules.tiltFromGravity(mean[0], mean[1], mean[2])!!
        val plausible = SensorProbeRules.gravityPlausible(tilt.gMagnitude)
        assertTrue(plausible)
        val verdict = SensorProbeRules.levelVerdict(tilt.tiltDeg, 0.0, plausible, anomalous)
        assertEquals("implausible", verdict)
        assertFalse(SensorProbeRules.isStable(0.0, plausible, anomalous))
        assertFalse(SensorProbeRules.levelGuide(verdict).contains("已水平"))
    }

    @Test fun directionSpreadSameDirectionIsZero() {
        val s = SensorProbeRules.directionSpreadDeg(
            listOf(doubleArrayOf(0.0, 0.0, 9.8), doubleArrayOf(0.0, 0.0, 10.2)),
        )!!
        assertEquals(0.0, s, 1e-9)
    }

    @Test fun directionSpreadSmallTiltSpread() {
        // 0° 与 atan(0.0087)≈0.5° 两样本，峰-峰夹角约 0.5°
        val a = doubleArrayOf(0.0, 0.0, 9.8)
        val b = doubleArrayOf(9.8 * kotlin.math.tan(Math.toRadians(0.4)), 0.0, 9.8)
        val s = SensorProbeRules.directionSpreadDeg(listOf(a, b))!!
        assertEquals(0.4, s, 0.01)
    }

    /** 回归：同倾角反向摆动（+30° / -30°）倾角标量极差为 0，但方向夹角是 60°，必须检出抖动。 */
    @Test fun directionSpreadCatchesOppositeDirectionsAtSameTilt() {
        val c = 9.8 * kotlin.math.cos(Math.toRadians(30.0))
        val k = 9.8 * kotlin.math.sin(Math.toRadians(30.0))
        val s = SensorProbeRules.directionSpreadDeg(
            listOf(doubleArrayOf(k, 0.0, c), doubleArrayOf(-k, 0.0, c)),
        )!!
        assertEquals(60.0, s, 1e-9)
    }

    /** 回归：整窗样本只有 ±4.905、均值朝 +z 平放方向也不能被当成水平（窗口级判定链）。 */
    @Test fun windowOppositeDirectionsIsNotVeryLevel() {
        val samples = List(10) { i ->
            if (i % 2 == 0) doubleArrayOf(4.905, 0.0, 8.496) else doubleArrayOf(-4.905, 0.0, 8.496)
        }
        val noise = SensorProbeRules.directionSpreadDeg(samples)!!
        val mean = SensorProbeRules.meanVector(samples)!!
        val tilt = SensorProbeRules.directionSpreadDeg(listOf(mean))!!
        assertEquals(0.0, tilt, 1e-9)
        val tiltFromMean = SensorProbeRules.tiltFromGravity(mean[0], mean[1], mean[2])!!
        assertEquals(0.0, tiltFromMean.tiltDeg, 1e-6)
        assertTrue(noise > 30.0)
        assertEquals("unstable", SensorProbeRules.levelVerdict(tiltFromMean.tiltDeg, noise))
        assertFalse(SensorProbeRules.isStable(noise))
    }

    /* ------------------------- stable / plausible ----------------------- */

    @Test fun isStableBoundary() {
        assertTrue(SensorProbeRules.isStable(0.5))
        assertFalse(SensorProbeRules.isStable(0.5000001))
        assertTrue(SensorProbeRules.isStable(0.0))
        assertFalse(SensorProbeRules.isStable(0.0, false))
        assertFalse(SensorProbeRules.isStable(0.5, false))
        assertFalse(SensorProbeRules.isStable(0.0, true, true))
        assertFalse(SensorProbeRules.isStable(0.0, false, true))
    }

    @Test fun gravityPlausibleBoundary() {
        assertTrue(SensorProbeRules.gravityPlausible(9.8))
        assertTrue(SensorProbeRules.gravityPlausible(5.0))
        assertTrue(SensorProbeRules.gravityPlausible(15.0))
        assertFalse(SensorProbeRules.gravityPlausible(4.9))
        assertFalse(SensorProbeRules.gravityPlausible(15.1))
        assertFalse(SensorProbeRules.gravityPlausible(Double.NaN))
    }

    /* --------------------------- levelVerdict --------------------------- */

    @Test fun levelVerdictUnstableBeatsTilt() {
        assertEquals("unstable", SensorProbeRules.levelVerdict(0.0, 1.0001))
        assertEquals("unstable", SensorProbeRules.levelVerdict(10.0, 2.0))
    }

    @Test fun levelVerdictNoiseExactlyOneNotUnstable() {
        assertEquals("very_level", SensorProbeRules.levelVerdict(0.0, 1.0))
    }

    @Test fun levelVerdictVeryLevelBoundary() {
        assertEquals("very_level", SensorProbeRules.levelVerdict(0.5, 0.0))
        assertEquals("level", SensorProbeRules.levelVerdict(0.5001, 0.0))
    }

    @Test fun levelVerdictLevelBoundary() {
        assertEquals("level", SensorProbeRules.levelVerdict(1.5, 0.0))
        assertEquals("slight", SensorProbeRules.levelVerdict(1.5001, 0.0))
    }

    @Test fun levelVerdictSlightBoundary() {
        assertEquals("slight", SensorProbeRules.levelVerdict(3.0, 0.0))
        assertEquals("tilted", SensorProbeRules.levelVerdict(3.0001, 0.0))
    }

    @Test fun levelVerdictNegativeTilt() {
        assertEquals("very_level", SensorProbeRules.levelVerdict(-1.0, 0.0))
    }

    @Test fun levelVerdictNaN() {
        assertEquals("tilted", SensorProbeRules.levelVerdict(Double.NaN, 0.0))
    }

    /** 回归：均值重力异常（(1,0,30)/(-1,0,30)，spread≈3.82 非零）时 noiseDeg 仍记 0 且不判水平。 */
    @Test fun windowImplausibleGravityWithNonZeroSpreadZeroesNoise() {
        val samples = listOf(doubleArrayOf(1.0, 0.0, 30.0), doubleArrayOf(-1.0, 0.0, 30.0))
        val spread = SensorProbeRules.directionSpreadDeg(samples)!!
        assertTrue(spread > 3.0)
        val mean = SensorProbeRules.meanVector(samples)!!
        val tilt = SensorProbeRules.tiltFromGravity(mean[0], mean[1], mean[2])!!
        val plausible = SensorProbeRules.gravityPlausible(tilt.gMagnitude)
        assertFalse(plausible)
        val noise = SensorProbeRules.levelNoiseDeg(spread, plausible)
        assertEquals(0.0, noise, 0.0)
        assertEquals("implausible", SensorProbeRules.levelVerdict(tilt.tiltDeg, noise, plausible, false))
        assertFalse(SensorProbeRules.isStable(noise, plausible, false))
    }

    @Test fun levelNoiseDegPassesThroughOnlyWhenWindowUsable() {
        assertEquals(0.3, SensorProbeRules.levelNoiseDeg(0.3, true), 0.0)
        assertEquals(0.0, SensorProbeRules.levelNoiseDeg(0.3, false), 0.0)
        assertEquals(0.0, SensorProbeRules.levelNoiseDeg(null, true), 0.0)
        assertEquals(0.0, SensorProbeRules.levelNoiseDeg(null, false), 0.0)
    }

    @Test fun levelVerdictImplausibleOverridesEverything() {
        assertEquals("implausible", SensorProbeRules.levelVerdict(0.0, 0.0, false))
        assertEquals("implausible", SensorProbeRules.levelVerdict(0.0, 5.0, false))
        assertEquals("implausible", SensorProbeRules.levelVerdict(45.0, 0.0, false))
        assertEquals("implausible", SensorProbeRules.levelVerdict(Double.NaN, 0.0, false))
        assertEquals("implausible", SensorProbeRules.levelVerdict(0.0, 0.0, true, true))
        assertEquals("implausible", SensorProbeRules.levelVerdict(0.0, 5.0, true, true))
        // 重力合理时不受影响
        assertEquals("very_level", SensorProbeRules.levelVerdict(0.0, 0.0, true))
    }

    /** 回归：重力模长不合理（0,0,1 / 0,0,30）不得给出任何水平结论。 */
    @Test fun windowImplausibleGravityNeverConfirmsLevel() {
        for (z in listOf(1.0, 30.0)) {
            val samples = List(8) { doubleArrayOf(0.0, 0.0, z) }
            val mean = SensorProbeRules.meanVector(samples)!!
            val tilt = SensorProbeRules.tiltFromGravity(mean[0], mean[1], mean[2])!!
            val noise = SensorProbeRules.directionSpreadDeg(samples)!!
            assertEquals(0.0, noise, 1e-9)
            val plausible = SensorProbeRules.gravityPlausible(tilt.gMagnitude)
            assertFalse(plausible)
            val verdict = SensorProbeRules.levelVerdict(tilt.tiltDeg, noise, plausible)
            assertEquals("implausible", verdict)
            assertFalse(SensorProbeRules.isStable(noise, plausible))
            assertTrue(SensorProbeRules.levelVerdictText(verdict).contains("无法判断"))
            assertFalse(SensorProbeRules.levelGuide(verdict).contains("已水平"))
        }
    }

    @Test fun levelVerdictTextAll() {
        assertEquals("几乎完全水平", SensorProbeRules.levelVerdictText("very_level"))
        assertEquals("基本水平", SensorProbeRules.levelVerdictText("level"))
        assertEquals("略有倾斜", SensorProbeRules.levelVerdictText("slight"))
        assertEquals("明显倾斜", SensorProbeRules.levelVerdictText("tilted"))
        assertEquals("读数不稳定（采样期间在移动）", SensorProbeRules.levelVerdictText("unstable"))
        assertEquals("读数异常（重力模长异常或窗口内存在越界样本），无法判断是否水平", SensorProbeRules.levelVerdictText("implausible"))
        assertEquals("未知", SensorProbeRules.levelVerdictText("bogus"))
    }

    @Test fun levelGuideUnstable() {
        val s = SensorProbeRules.levelGuide("unstable")
        assertTrue(s.contains("稳固") || s.contains("静止"))
        assertTrue(s.contains("校准"))
    }

    @Test fun levelGuideVeryLevel() {
        val s = SensorProbeRules.levelGuide("very_level")
        assertTrue(s.contains("水平"))
        assertTrue(s.contains("校准"))
    }

    @Test fun levelGuideTilted() {
        val s = SensorProbeRules.levelGuide("tilted")
        assertTrue(s.contains("垫") || s.contains("薄片"))
        assertTrue(s.contains("roll") && s.contains("pitch"))
        assertTrue(s.contains("校准"))
    }

    @Test fun levelGuideImplausible() {
        val s = SensorProbeRules.levelGuide("implausible")
        assertTrue(s.contains("9.8"))
        assertTrue(s.contains("校准"))
        assertFalse(s.contains("已水平"))
    }

    @Test fun levelGuideAllBranchesMentionCalibration() {
        for (v in listOf("very_level", "level", "slight", "tilted", "unstable", "implausible", "other")) {
            assertTrue(v, SensorProbeRules.levelGuide(v).contains("校准"))
        }
    }

    /* --------------------------- meanVector ----------------------------- */

    @Test fun meanVectorEmpty() {
        assertNull(SensorProbeRules.meanVector(emptyList()))
    }

    @Test fun meanVectorSingle() {
        val m = SensorProbeRules.meanVector(listOf(doubleArrayOf(1.0, 2.0, 3.0)))!!
        assertEquals(1.0, m[0], 1e-9)
        assertEquals(2.0, m[1], 1e-9)
        assertEquals(3.0, m[2], 1e-9)
    }

    @Test fun meanVectorMultiple() {
        val m = SensorProbeRules.meanVector(
            listOf(doubleArrayOf(1.0, 2.0, 3.0), doubleArrayOf(3.0, 4.0, 5.0)),
        )!!
        assertEquals(2.0, m[0], 1e-9)
        assertEquals(3.0, m[1], 1e-9)
        assertEquals(4.0, m[2], 1e-9)
    }

    @Test fun meanVectorSkipsInvalid() {
        val m = SensorProbeRules.meanVector(
            listOf(
                doubleArrayOf(1.0, 2.0, 3.0),
                doubleArrayOf(Double.NaN, 0.0, 0.0),
                doubleArrayOf(0.0, Double.POSITIVE_INFINITY, 0.0),
                doubleArrayOf(1.0, 2.0),
                doubleArrayOf(3.0, 4.0, 5.0),
            ),
        )!!
        assertEquals(2.0, m[0], 1e-9)
        assertEquals(3.0, m[1], 1e-9)
        assertEquals(4.0, m[2], 1e-9)
    }

    @Test fun meanVectorAllInvalid() {
        assertNull(
            SensorProbeRules.meanVector(
                listOf(doubleArrayOf(Double.NaN, 0.0, 0.0), doubleArrayOf(1.0, 2.0)),
            ),
        )
    }

    @Test fun magnitudeValues() {
        assertEquals(5.0, SensorProbeRules.magnitude(doubleArrayOf(3.0, 4.0, 0.0)), 1e-9)
        assertEquals(0.0, SensorProbeRules.magnitude(doubleArrayOf(0.0, 0.0, 0.0)), 1e-9)
    }

    /* --------------------------- analyzeMetal --------------------------- */

    @Test fun analyzeMetalSingleSample() {
        val baseline = doubleArrayOf(25.0, 0.0, 0.0)
        val a = SensorProbeRules.analyzeMetal(
            baseline,
            listOf(MetalSample(100L, 33.0, 0.0, 0.0)),
            8.0,
        )!!
        assertEquals(25.0, a.baselineMagUt, 1e-9)
        assertEquals(8.0, a.peakDeltaVecUt, 1e-9)
        assertEquals(8.0, a.peakDeltaMagUt, 1e-9)
        assertEquals(33.0, a.currentMeanMagUt, 1e-9)
        assertEquals(1, a.exceedSamples)
        assertEquals(0L, a.exceedSpanMs)
        assertEquals(1, a.sampleCount)
        assertEquals("weak", a.verdict)
    }

    @Test fun analyzeMetalDeltaVecVsDeltaMag() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        // 旋转到 y 轴：模长仍为 30，但矢量差为 30*sqrt(2)
        val a = SensorProbeRules.analyzeMetal(
            baseline,
            listOf(MetalSample(0L, 0.0, 30.0, 0.0)),
            8.0,
        )!!
        assertEquals(30.0 * sqrt(2.0), a.peakDeltaVecUt, 1e-9)
        assertEquals(0.0, a.peakDeltaMagUt, 1e-9)
        assertEquals("strong", a.verdict)
    }

    @Test fun analyzeMetalPeakAcrossSamples() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(
            MetalSample(0L, 33.0, 0.0, 0.0),
            MetalSample(10L, 38.0, 0.0, 0.0),
            MetalSample(20L, 30.0, 4.0, 0.0),
        )
        val a = SensorProbeRules.analyzeMetal(baseline, samples, 8.0)!!
        assertEquals(8.0, a.peakDeltaVecUt, 1e-9)
        assertEquals(8.0, a.peakDeltaMagUt, 1e-9)
        assertEquals(1, a.exceedSamples)
        assertEquals(0L, a.exceedSpanMs)
        assertEquals(3, a.sampleCount)
        val mx = (33.0 + 38.0 + 30.0) / 3.0
        val my = 4.0 / 3.0
        assertEquals(sqrt(mx * mx + my * my), a.currentMeanMagUt, 1e-9)
    }

    @Test fun analyzeMetalExceedSpanUnsorted() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(
            MetalSample(300L, 36.0, 0.0, 0.0),
            MetalSample(100L, 36.0, 0.0, 0.0),
            MetalSample(200L, 30.0, 0.0, 0.0),
            MetalSample(50L, 36.0, 0.0, 0.0),
        )
        val a = SensorProbeRules.analyzeMetal(baseline, samples, 5.0)!!
        assertEquals(3, a.exceedSamples)
        assertEquals(250L, a.exceedSpanMs)
    }

    @Test fun analyzeMetalSingleExceedSpanZero() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(
            MetalSample(500L, 31.0, 0.0, 0.0),
            MetalSample(100L, 40.0, 0.0, 0.0),
        )
        val a = SensorProbeRules.analyzeMetal(baseline, samples, 5.0)!!
        assertEquals(1, a.exceedSamples)
        assertEquals(0L, a.exceedSpanMs)
    }

    @Test fun analyzeMetalZeroExceed() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(
            MetalSample(0L, 31.0, 0.0, 0.0),
            MetalSample(100L, 32.0, 0.0, 0.0),
        )
        val a = SensorProbeRules.analyzeMetal(baseline, samples, 5.0)!!
        assertEquals(0, a.exceedSamples)
        assertEquals(0L, a.exceedSpanMs)
        assertEquals("none", a.verdict)
    }

    @Test fun analyzeMetalSkipsNaN() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(
            MetalSample(0L, Double.NaN, 0.0, 0.0),
            MetalSample(10L, 32.0, 0.0, 0.0),
            MetalSample(20L, 0.0, Double.POSITIVE_INFINITY, 0.0),
            MetalSample(30L, 34.0, 0.0, 0.0),
        )
        val a = SensorProbeRules.analyzeMetal(baseline, samples, 5.0)!!
        assertEquals(2, a.sampleCount)
        assertEquals(33.0, a.currentMeanMagUt, 1e-9)
    }

    @Test fun analyzeMetalAllInvalidSamples() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(MetalSample(0L, Double.NaN, 0.0, 0.0))
        assertNull(SensorProbeRules.analyzeMetal(baseline, samples, 8.0))
    }

    @Test fun analyzeMetalInvalidBaseline() {
        val samples = listOf(MetalSample(0L, 30.0, 0.0, 0.0))
        assertNull(SensorProbeRules.analyzeMetal(doubleArrayOf(1.0, 0.0, 0.0), samples, 8.0))
        assertNull(SensorProbeRules.analyzeMetal(doubleArrayOf(4.99, 0.0, 0.0), samples, 8.0))
        assertNull(SensorProbeRules.analyzeMetal(doubleArrayOf(Double.NaN, 0.0, 0.0), samples, 8.0))
        assertNull(SensorProbeRules.analyzeMetal(doubleArrayOf(30.0, 0.0), samples, 8.0))
    }

    @Test fun analyzeMetalEmptySamples() {
        assertNull(SensorProbeRules.analyzeMetal(doubleArrayOf(30.0, 0.0, 0.0), emptyList(), 8.0))
    }

    @Test fun analyzeMetalInvalidThreshold() {
        val baseline = doubleArrayOf(30.0, 0.0, 0.0)
        val samples = listOf(MetalSample(0L, 30.0, 0.0, 0.0))
        assertNull(SensorProbeRules.analyzeMetal(baseline, samples, 0.0))
        assertNull(SensorProbeRules.analyzeMetal(baseline, samples, -1.0))
        assertNull(SensorProbeRules.analyzeMetal(baseline, samples, Double.NaN))
    }

    @Test fun analyzeMetalExactThresholdBoundary() {
        val baseline = doubleArrayOf(25.0, 0.0, 0.0)
        val samples = listOf(MetalSample(0L, 33.0, 0.0, 0.0))
        val a = SensorProbeRules.analyzeMetal(baseline, samples, 8.0)!!
        assertEquals(1, a.exceedSamples)
        assertEquals("weak", a.verdict)
    }

    /* --------------------------- metalVerdict --------------------------- */

    @Test fun metalVerdictBoundaries() {
        assertEquals("none", SensorProbeRules.metalVerdict(7.99, 8.0))
        assertEquals("weak", SensorProbeRules.metalVerdict(8.0, 8.0))
        assertEquals("weak", SensorProbeRules.metalVerdict(23.99, 8.0))
        assertEquals("strong", SensorProbeRules.metalVerdict(24.0, 8.0))
    }

    @Test fun metalVerdictTextAll() {
        assertEquals("未检出明显扰动", SensorProbeRules.metalVerdictText("none"))
        assertTrue(SensorProbeRules.metalVerdictText("weak").contains("姿态变化"))
        assertTrue(SensorProbeRules.metalVerdictText("strong").contains("原因未确定"))
        assertEquals("未知", SensorProbeRules.metalVerdictText("weird"))
    }

    @Test fun rotationAloneTriggersStrongVerdict() {
        // 姿态导致：基线 (30,0,0) 旋转到 (0,30,0)，模长不变但矢量差 30*sqrt(2)≈42.43 µT
        val a = SensorProbeRules.analyzeMetal(
            doubleArrayOf(30.0, 0.0, 0.0),
            listOf(MetalSample(0L, 0.0, 30.0, 0.0)),
            8.0,
        )!!
        assertEquals(42.43, a.peakDeltaVecUt, 0.01)
        assertEquals("strong", a.verdict)
    }

    @Test fun metalGuideAccuracyUnreliable() {
        val s = SensorProbeRules.metalGuide("none", "unreliable", true)
        assertTrue(s.contains("8 字"))
        assertTrue(s.contains("扫动"))
    }

    @Test fun metalGuideAccuracyLow() {
        val s = SensorProbeRules.metalGuide("weak", "low", true)
        assertTrue(s.contains("8 字"))
        assertTrue(s.contains("磁吸") || s.contains("复测"))
    }

    @Test fun metalGuideFieldImplausible() {
        val s = SensorProbeRules.metalGuide("none", "high", false)
        assertTrue(s.contains("25–65") || s.contains("地磁"))
        assertTrue(s.contains("超出本工具参考区间 20–80"))
    }

    @Test fun metalGuideWeakAndStrong() {
        val w = SensorProbeRules.metalGuide("weak", "high", true)
        assertTrue(w.contains("姿态"))
        assertTrue(w.contains("磁吸") || w.contains("复测"))
        val st = SensorProbeRules.metalGuide("strong", "high", true)
        assertTrue(st.contains("姿态"))
        assertTrue(st.contains("磁吸") || st.contains("复测"))
    }

    @Test fun metalGuideNone() {
        val s = SensorProbeRules.metalGuide("none", "medium", true)
        assertTrue(s.contains("扫动"))
        assertTrue(s.contains("姿态"))
    }

    /* ------------------------- field / accuracy ------------------------- */

    @Test fun metalFieldPlausibleBoundaries() {
        assertTrue(SensorProbeRules.metalFieldPlausible(20.0))
        assertFalse(SensorProbeRules.metalFieldPlausible(19.99))
        assertTrue(SensorProbeRules.metalFieldPlausible(80.0))
        assertFalse(SensorProbeRules.metalFieldPlausible(80.01))
    }

    @Test fun metalFieldNote() {
        assertTrue(SensorProbeRules.metalFieldNote(45.0, true).contains("地磁"))
        assertTrue(SensorProbeRules.metalFieldNote(5.0, false).contains("未校准"))
        val note22 = SensorProbeRules.metalFieldNote(22.0, true)
        assertTrue(SensorProbeRules.metalFieldPlausible(22.0))
        assertTrue(note22.contains("20–80"))
        assertTrue(note22.contains("25–65"))
        val note75 = SensorProbeRules.metalFieldNote(75.0, true)
        assertTrue(SensorProbeRules.metalFieldPlausible(75.0))
        assertTrue(note75.contains("20–80"))
        assertTrue(note75.contains("25–65"))
        assertTrue(SensorProbeRules.metalFieldNote(19.99, false).contains("超出本工具参考区间 20–80"))
        assertTrue(SensorProbeRules.metalFieldNote(80.01, false).contains("超出本工具参考区间 20–80"))
    }

    @Test fun accuracyLabels() {
        assertEquals("unreliable", SensorProbeRules.accuracyLabel(0))
        assertEquals("low", SensorProbeRules.accuracyLabel(1))
        assertEquals("medium", SensorProbeRules.accuracyLabel(2))
        assertEquals("high", SensorProbeRules.accuracyLabel(3))
        assertEquals("unknown", SensorProbeRules.accuracyLabel(-1))
        assertEquals("unknown", SensorProbeRules.accuracyLabel(9))
    }

    @Test fun round2Values() {
        assertEquals(1.23, SensorProbeRules.round2(1.234), 0.0)
        assertEquals(1.24, SensorProbeRules.round2(1.236), 0.0)
        assertEquals(-1.24, SensorProbeRules.round2(-1.236), 0.0)
        assertEquals(0.0, SensorProbeRules.round2(0.0), 0.0)
    }

    /* ----------------------------- parseArgs ---------------------------- */

    @Test fun parseArgsDefaults() {
        val a = SensorProbeRules.parseArgs(null, null, null, null, null)
        assertNull(a.error)
        assertEquals("level", a.action)
        assertEquals(600, a.windowMs)
        assertEquals(1500, a.baselineMs)
        assertEquals(3000, a.durationMs)
        assertEquals(8.0, a.thresholdUt, 0.0)
    }

    @Test fun parseArgsActionTrimLower() {
        val a = SensorProbeRules.parseArgs(JsonPrimitive(" METAL "), null, null, null, null)
        assertNull(a.error)
        assertEquals("metal", a.action)
    }

    @Test fun parseArgsActionInvalidValue() {
        val a = SensorProbeRules.parseArgs(JsonPrimitive("gyro"), null, null, null, null)
        assertEquals("ERROR: action 仅支持 level|metal", a.error)
        assertTrue(a.action.isNotEmpty())
    }

    @Test fun parseArgsActionWrongType() {
        assertEquals(
            "ERROR: action 需为字符串 level|metal",
            SensorProbeRules.parseArgs(JsonPrimitive(1), null, null, null, null).error,
        )
        assertEquals(
            "ERROR: action 需为字符串 level|metal",
            SensorProbeRules.parseArgs(JsonPrimitive(true), null, null, null, null).error,
        )
        assertEquals(
            "ERROR: action 需为字符串 level|metal",
            SensorProbeRules.parseArgs(JsonArray(emptyList()), null, null, null, null).error,
        )
    }

    @Test fun parseArgsWindowStringRejected() {
        val a = SensorProbeRules.parseArgs(null, JsonPrimitive("600"), null, null, null)
        assertEquals("ERROR: window_ms 需为 100-3000 的整数", a.error)
    }

    @Test fun parseArgsWindowRange() {
        assertEquals(
            "ERROR: window_ms 需为 100-3000 的整数",
            SensorProbeRules.parseArgs(null, JsonPrimitive(99), null, null, null).error,
        )
        assertEquals(
            "ERROR: window_ms 需为 100-3000 的整数",
            SensorProbeRules.parseArgs(null, JsonPrimitive(3001), null, null, null).error,
        )
        assertEquals(
            "ERROR: window_ms 需为 100-3000 的整数",
            SensorProbeRules.parseArgs(null, JsonPrimitive(600.5), null, null, null).error,
        )
        assertEquals(
            "ERROR: window_ms 需为 100-3000 的整数",
            SensorProbeRules.parseArgs(null, JsonPrimitive(true), null, null, null).error,
        )
        assertNull(SensorProbeRules.parseArgs(null, JsonPrimitive(100), null, null, null).error)
        assertNull(SensorProbeRules.parseArgs(null, JsonPrimitive(3000), null, null, null).error)
        assertEquals(100, SensorProbeRules.parseArgs(null, JsonPrimitive(100), null, null, null).windowMs)
        assertEquals(3000, SensorProbeRules.parseArgs(null, JsonPrimitive(3000), null, null, null).windowMs)
    }

    @Test fun parseArgsBaselineRange() {
        assertEquals(
            "ERROR: baseline_ms 需为 500-5000 的整数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, JsonPrimitive(499), null, null).error,
        )
        assertEquals(
            "ERROR: baseline_ms 需为 500-5000 的整数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, JsonPrimitive(5001), null, null).error,
        )
        assertNull(SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, JsonPrimitive(500), null, null).error)
        assertNull(SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, JsonPrimitive(5000), null, null).error)
        assertEquals(500, SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, JsonPrimitive(500), null, null).baselineMs)
        assertEquals(5000, SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, JsonPrimitive(5000), null, null).baselineMs)
    }

    @Test fun parseArgsDurationRange() {
        assertEquals(
            "ERROR: duration_ms 需为 500-15000 的整数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, JsonPrimitive(499), null).error,
        )
        assertEquals(
            "ERROR: duration_ms 需为 500-15000 的整数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, JsonPrimitive(15001), null).error,
        )
        assertNull(SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, JsonPrimitive(500), null).error)
        assertNull(SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, JsonPrimitive(15000), null).error)
        assertEquals(500, SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, JsonPrimitive(500), null).durationMs)
        assertEquals(15000, SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, JsonPrimitive(15000), null).durationMs)
    }

    @Test fun parseArgsThresholdRange() {
        assertEquals(
            "ERROR: threshold_ut 需为 0.5-100.0 的数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(0.49)).error,
        )
        assertEquals(
            "ERROR: threshold_ut 需为 0.5-100.0 的数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(100.01)).error,
        )
        assertNull(SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(0.5)).error)
        assertNull(SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(100.0)).error)
        assertEquals(
            0.5,
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(0.5)).thresholdUt,
            0.0,
        )
        assertEquals(
            100.0,
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(100.0)).thresholdUt,
            0.0,
        )
    }

    @Test fun parseArgsThresholdStringRejected() {
        assertEquals(
            "ERROR: threshold_ut 需为 0.5-100.0 的数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive("8.0")).error,
        )
        assertEquals(
            "ERROR: threshold_ut 需为 0.5-100.0 的数",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), null, null, null, JsonPrimitive(false)).error,
        )
    }

    @Test fun parseArgsLevelCrossChecks() {
        assertEquals(
            "ERROR: baseline_ms/duration_ms/threshold_ut 仅支持 action=metal",
            SensorProbeRules.parseArgs(null, null, JsonPrimitive(1000), null, null).error,
        )
        assertEquals(
            "ERROR: baseline_ms/duration_ms/threshold_ut 仅支持 action=metal",
            SensorProbeRules.parseArgs(null, null, null, JsonPrimitive(1000), null).error,
        )
        assertEquals(
            "ERROR: baseline_ms/duration_ms/threshold_ut 仅支持 action=metal",
            SensorProbeRules.parseArgs(null, null, null, null, JsonPrimitive(10.0)).error,
        )
    }

    @Test fun parseArgsMetalCrossCheck() {
        assertEquals(
            "ERROR: window_ms 仅支持 action=level",
            SensorProbeRules.parseArgs(JsonPrimitive("metal"), JsonPrimitive(600), null, null, null).error,
        )
        assertNull(
            SensorProbeRules.parseArgs(
                JsonPrimitive("metal"), null, JsonPrimitive(1500), JsonPrimitive(3000), JsonPrimitive(8.0),
            ).error,
        )
    }

    @Test fun parseArgsJsonNullTreatedAsMissing() {
        val a = SensorProbeRules.parseArgs(
            JsonNull, JsonNull, JsonNull, JsonNull, JsonNull,
        )
        assertNull(a.error)
        assertEquals("level", a.action)
        assertEquals(600, a.windowMs)
        val m = SensorProbeRules.parseArgs(
            JsonPrimitive("metal"), JsonNull, JsonPrimitive(1500), null, null,
        )
        assertNull(m.error)
        assertEquals("metal", m.action)
    }

    @Test fun parseArgsTypeValidationBeforeCrossCheck() {
        // action=level 且 baseline_ms 非法：先报类型/范围错误
        assertEquals(
            "ERROR: baseline_ms 需为 500-5000 的整数",
            SensorProbeRules.parseArgs(null, null, JsonPrimitive(1), null, null).error,
        )
    }

    /* ------------------------------ LIMITS ------------------------------ */

    @Test fun limitsHasSevenNonEmptyEntries() {
        assertEquals(7, SensorProbeRules.LIMITS.size)
        for (s in SensorProbeRules.LIMITS) {
            assertTrue(s.isNotBlank())
        }
        assertTrue(SensorProbeRules.LIMITS[2].contains("姿态"))
    }

    @Test fun constantsMatchSpec() {
        assertEquals(600, SensorProbeRules.DEFAULT_WINDOW_MS)
        assertEquals(100..3000, SensorProbeRules.WINDOW_MS_RANGE)
        assertEquals(1500, SensorProbeRules.DEFAULT_BASELINE_MS)
        assertEquals(500..5000, SensorProbeRules.BASELINE_MS_RANGE)
        assertEquals(3000, SensorProbeRules.DEFAULT_DURATION_MS)
        assertEquals(500..15000, SensorProbeRules.DURATION_MS_RANGE)
        assertEquals(8.0, SensorProbeRules.DEFAULT_THRESHOLD_UT, 0.0)
        assertEquals(0.5, SensorProbeRules.STABLE_NOISE_DEG, 0.0)
        assertEquals(1.0, SensorProbeRules.UNSTABLE_NOISE_DEG, 0.0)
        assertEquals(5.0, SensorProbeRules.MIN_BASELINE_UT, 0.0)
    }
}
