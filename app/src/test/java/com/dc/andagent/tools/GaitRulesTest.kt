package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class GaitRulesTest {

    /* ------------------------------ helpers ----------------------------- */

    private fun sineSamples(
        cadenceSpm: Double,
        steps: Int,
        amp: Double = 2.0,
        hz: Int = 50,
    ): List<GaitSample> {
        val periodMs = 60000.0 / cadenceSpm
        val durationMs = steps * periodMs
        val dtMs = 1000L / hz
        val n = (durationMs / dtMs).toInt()
        val out = ArrayList<GaitSample>()
        for (k in 0..n) {
            val tMs = k * dtMs
            val m = 9.81 + amp * kotlin.math.sin(2.0 * Math.PI * cadenceSpm / 60.0 * (tMs / 1000.0))
            out.add(GaitSample(tMs, m, 0.0, 0.0))
        }
        return out
    }

    private fun baselineSignal(
        durationMs: Long,
        dtMs: Long = 20L,
        base: Double = 9.81,
    ): MutableList<GaitSample> {
        val out = ArrayList<GaitSample>()
        var t = 0L
        while (t <= durationMs) {
            out.add(GaitSample(t, base, 0.0, 0.0))
            t += dtMs
        }
        return out
    }

    private fun withSpikes(
        spikes: Map<Long, Double>,
        durationMs: Long,
        dtMs: Long = 20L,
        base: Double = 9.81,
    ): List<GaitSample> {
        val list = baselineSignal(durationMs, dtMs, base)
        for ((t, mag) in spikes) {
            val idx = (t / dtMs).toInt()
            list[idx] = GaitSample(t, mag, 0.0, 0.0)
        }
        return list
    }

    /* ----------------------------- parseArgs ---------------------------- */

    @Test fun parseArgsNullDefault() {
        val a = GaitRules.parseArgs(null)
        assertEquals(10000, a.durationMs)
        assertNull(a.error)
    }

    @Test fun parseArgsJsonNullDefault() {
        val a = GaitRules.parseArgs(JsonNull)
        assertEquals(10000, a.durationMs)
        assertNull(a.error)
    }

    @Test fun parseArgsMinBoundary() {
        val a = GaitRules.parseArgs(JsonPrimitive(3000))
        assertEquals(3000, a.durationMs)
        assertNull(a.error)
    }

    @Test fun parseArgsMaxBoundary() {
        val a = GaitRules.parseArgs(JsonPrimitive(30000))
        assertEquals(30000, a.durationMs)
        assertNull(a.error)
    }

    @Test fun parseArgsBelowMinError() {
        val a = GaitRules.parseArgs(JsonPrimitive(2999))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    @Test fun parseArgsAboveMaxError() {
        val a = GaitRules.parseArgs(JsonPrimitive(30001))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    @Test fun parseArgsStringRejected() {
        val a = GaitRules.parseArgs(JsonPrimitive("10000"))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    @Test fun parseArgsDecimalRejected() {
        val a = GaitRules.parseArgs(JsonPrimitive(10000.5))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    @Test fun parseArgsBooleanRejected() {
        val a = GaitRules.parseArgs(JsonPrimitive(true))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    @Test fun parseArgsArrayRejected() {
        val a = GaitRules.parseArgs(JsonArray(listOf(JsonPrimitive(10000))))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    @Test fun parseArgsObjectRejected() {
        val a = GaitRules.parseArgs(JsonObject(mapOf("duration_ms" to JsonPrimitive(10000))))
        assertEquals(10000, a.durationMs)
        assertEquals("ERROR: duration_ms 需为 3000-30000 的整数", a.error)
    }

    /* ---------------------------- cadenceBand --------------------------- */

    @Test fun cadenceBandSlowBelow80() {
        assertEquals("slow", GaitRules.cadenceBand(79.999))
    }

    @Test fun cadenceBandWalkingAt80() {
        assertEquals("walking", GaitRules.cadenceBand(80.0))
    }

    @Test fun cadenceBandWalkingBelow130() {
        assertEquals("walking", GaitRules.cadenceBand(129.999))
    }

    @Test fun cadenceBandBriskAt130() {
        assertEquals("brisk", GaitRules.cadenceBand(130.0))
    }

    @Test fun cadenceBandBriskBelow160() {
        assertEquals("brisk", GaitRules.cadenceBand(159.999))
    }

    @Test fun cadenceBandRunningAt160() {
        assertEquals("running", GaitRules.cadenceBand(160.0))
    }

    /* --------------------------- sine signals --------------------------- */

    @Test fun sine60Spm() {
        val a = GaitRules.analyze(sineSamples(60.0, 12))!!
        assertEquals(12, a.stepCount)
        assertEquals(60.0, a.cadenceSpm!!, 2.0)
        assertEquals(60000.0 / 60.0, a.intervalMeanMs!!, 5.0)
        assertTrue(a.intervalCv!! < 0.05)
        assertEquals("regular", a.regularity)
        assertEquals("slow", a.verdict)
    }

    @Test fun sine100Spm() {
        val a = GaitRules.analyze(sineSamples(100.0, 12))!!
        assertEquals(12, a.stepCount)
        assertEquals(100.0, a.cadenceSpm!!, 2.0)
        assertEquals(60000.0 / 100.0, a.intervalMeanMs!!, 5.0)
        assertTrue(a.intervalCv!! < 0.05)
        assertEquals("regular", a.regularity)
        assertEquals("walking", a.verdict)
    }

    @Test fun sine120Spm() {
        val a = GaitRules.analyze(sineSamples(120.0, 12))!!
        assertEquals(12, a.stepCount)
        assertEquals(120.0, a.cadenceSpm!!, 2.0)
        assertEquals(60000.0 / 120.0, a.intervalMeanMs!!, 5.0)
        assertTrue(a.intervalCv!! < 0.05)
        assertEquals("regular", a.regularity)
        assertEquals("walking", a.verdict)
    }

    @Test fun sine150Spm() {
        val a = GaitRules.analyze(sineSamples(150.0, 12))!!
        assertEquals(12, a.stepCount)
        assertEquals(150.0, a.cadenceSpm!!, 2.0)
        assertEquals(60000.0 / 150.0, a.intervalMeanMs!!, 5.0)
        assertTrue(a.intervalCv!! < 0.05)
        assertEquals("regular", a.regularity)
        assertEquals("brisk", a.verdict)
    }

    @Test fun sine180Spm() {
        val a = GaitRules.analyze(sineSamples(180.0, 12))!!
        assertEquals(12, a.stepCount)
        assertEquals(180.0, a.cadenceSpm!!, 2.0)
        assertEquals(60000.0 / 180.0, a.intervalMeanMs!!, 5.0)
        assertTrue(a.intervalCv!! < 0.05)
        assertEquals("regular", a.regularity)
        assertEquals("running", a.verdict)
    }

    /* ----------------------------- stationary --------------------------- */

    @Test fun stationaryConstant() {
        val a = GaitRules.analyze(baselineSignal(2000))!!
        assertEquals(0, a.stepCount)
        assertEquals("stationary", a.verdict)
        assertTrue(a.motionStd < 0.25)
        assertNull(a.cadenceSpm)
        assertNull(a.intervalMeanMs)
        assertNull(a.intervalStdMs)
        assertNull(a.intervalCv)
        assertNull(a.intervalMinMs)
        assertNull(a.intervalMaxMs)
        assertNull(a.amplitudeMean)
        assertNull(a.amplitudeMax)
        assertEquals("unknown", a.regularity)
    }

    @Test fun stationarySmallNoise() {
        val samples = ArrayList<GaitSample>()
        var t = 0L
        var i = 0
        while (t <= 2000L) {
            val m = if (i % 2 == 0) 9.86 else 9.76
            samples.add(GaitSample(t, m, 0.0, 0.0))
            t += 20L
            i++
        }
        val a = GaitRules.analyze(samples)!!
        assertEquals(0, a.stepCount)
        assertEquals("stationary", a.verdict)
        assertTrue(a.motionStd < 0.25)
    }

    @Test fun slowSquareWaveNoSteps() {
        val samples = ArrayList<GaitSample>()
        var t = 0L
        while (t <= 6000L) {
            val high = (t % 2000L) < 1000L
            val m = if (high) 10.21 else 9.41
            samples.add(GaitSample(t, m, 0.0, 0.0))
            t += 20L
        }
        val a = GaitRules.analyze(samples)!!
        assertEquals(0, a.stepCount)
        assertEquals("no_steps", a.verdict)
        assertTrue(a.motionStd >= 0.25)
    }

    /* --------------------------- few steps ------------------------------ */

    @Test fun oneStepInsufficient() {
        val a = GaitRules.analyze(withSpikes(mapOf(600L to 11.0), 1400L))!!
        assertEquals(1, a.stepCount)
        assertNull(a.cadenceSpm)
        assertNull(a.intervalMeanMs)
        assertNull(a.intervalStdMs)
        assertNull(a.intervalCv)
        assertNull(a.intervalMinMs)
        assertNull(a.intervalMaxMs)
        assertNotNull(a.amplitudeMean)
        assertNotNull(a.amplitudeMax)
        assertEquals(1.19, a.amplitudeMean!!, 1e-6)
        assertEquals(1.19, a.amplitudeMax!!, 1e-6)
        assertEquals("unknown", a.regularity)
        assertEquals("insufficient_steps", a.verdict)
    }

    @Test fun twoStepsInsufficient() {
        val a = GaitRules.analyze(withSpikes(mapOf(300L to 11.0, 900L to 11.0), 1400L))!!
        assertEquals(2, a.stepCount)
        assertEquals(100.0, a.cadenceSpm!!, 1e-6)
        assertEquals(600.0, a.intervalMeanMs!!, 1e-6)
        assertEquals("unknown", a.regularity)
        assertEquals("insufficient_steps", a.verdict)
    }

    @Test fun fiveStepsInsufficient() {
        val spikes = (0 until 5).associate { (300L + it * 600L) to 11.0 }
        val a = GaitRules.analyze(withSpikes(spikes, 3200L))!!
        assertEquals(5, a.stepCount)
        assertEquals(100.0, a.cadenceSpm!!, 1e-6)
        assertEquals("unknown", a.regularity)
        assertEquals("insufficient_steps", a.verdict)
    }

    @Test fun sixStepsRegularWalking() {
        val spikes = (0 until 6).associate { (300L + it * 600L) to 11.0 }
        val a = GaitRules.analyze(withSpikes(spikes, 3600L))!!
        assertEquals(6, a.stepCount)
        assertEquals(100.0, a.cadenceSpm!!, 1e-6)
        assertEquals(600.0, a.intervalMeanMs!!, 1e-6)
        assertEquals(0.0, a.intervalStdMs!!, 1e-6)
        assertEquals(0.0, a.intervalCv!!, 1e-6)
        assertEquals(600L, a.intervalMinMs)
        assertEquals(600L, a.intervalMaxMs)
        assertEquals("regular", a.regularity)
        assertEquals("walking", a.verdict)
    }

    /* --------------------------- irregularity --------------------------- */

    @Test fun irregularStepsVerdictIrregular() {
        val times = listOf(300L, 700L, 1600L, 2100L, 3100L, 3550L, 4400L)
        val spikes = times.associateWith { 11.0 }
        val a = GaitRules.analyze(withSpikes(spikes, 4800L, dtMs = 10L))!!
        assertEquals(7, a.stepCount)
        assertTrue(a.intervalCv!! > 0.35)
        assertEquals("irregular", a.regularity)
        assertEquals("irregular", a.verdict)
    }

    @Test fun somewhatIrregularVerdictStillWalking() {
        val times = listOf(300L, 700L, 1200L, 1800L, 2200L, 2800L)
        val spikes = times.associateWith { 11.0 }
        val a = GaitRules.analyze(withSpikes(spikes, 3200L, dtMs = 10L))!!
        assertEquals(6, a.stepCount)
        assertTrue(a.intervalCv!! > 0.15)
        assertTrue(a.intervalCv!! <= 0.35)
        assertEquals("somewhat_irregular", a.regularity)
        assertEquals("walking", a.verdict)
    }

    /* ---------------------------- refractory ---------------------------- */

    @Test fun refractory100msSingleStep() {
        val a = GaitRules.analyze(withSpikes(mapOf(500L to 11.0, 600L to 11.0), 1400L))!!
        assertEquals(1, a.stepCount)
        assertEquals("insufficient_steps", a.verdict)
    }

    @Test fun refractoryReplacesWithHigherPeak() {
        val spikes = mapOf(500L to 10.81, 600L to 11.81, 900L to 11.0)
        val a = GaitRules.analyze(withSpikes(spikes, 1400L))!!
        assertEquals(2, a.stepCount)
        assertEquals(300L, a.intervalMinMs)
        assertTrue(a.amplitudeMax!! > 1.5)
    }

    @Test fun refractoryKeepsEarlierWhenLower() {
        val spikes = mapOf(500L to 11.81, 600L to 10.81, 900L to 11.0)
        val a = GaitRules.analyze(withSpikes(spikes, 1400L))!!
        assertEquals(2, a.stepCount)
        assertEquals(400L, a.intervalMinMs)
        assertTrue(a.amplitudeMax!! > 1.5)
    }

    @Test fun refractoryExactly250msTwoSteps() {
        val a = GaitRules.analyze(withSpikes(mapOf(500L to 11.0, 750L to 11.0), 1400L, dtMs = 10L))!!
        assertEquals(2, a.stepCount)
        assertEquals(250L, a.intervalMinMs)
    }

    /* ------------------------------ plateau ----------------------------- */

    @Test fun plateauPicksLastSample() {
        val spikes = mapOf(500L to 11.0, 520L to 11.0, 900L to 11.0)
        val a = GaitRules.analyze(withSpikes(spikes, 1400L))!!
        assertEquals(2, a.stepCount)
        assertEquals(380L, a.intervalMinMs)
    }

    @Test fun descendingPlateauNotPeak() {
        val spikes = HashMap<Long, Double>()
        spikes[500L] = 14.0
        for (t in 520L..800L step 20L) spikes[t] = 13.0
        val a = GaitRules.analyze(withSpikes(spikes, 1400L))!!
        assertEquals(1, a.stepCount)
        assertNull(a.intervalMeanMs)
        assertEquals("insufficient_steps", a.verdict)
    }

    /* --------------------------- amplitude boundary --------------------- */

    @Test fun amplitudeExactlyHalfBoundaryAccepted() {
        val a = GaitRules.analyze(withSpikes(mapOf(600L to 10.5), 1400L, base = 10.0))!!
        assertEquals(1, a.stepCount)
    }

    @Test fun amplitudeBelowHalfRejectedNoSteps() {
        // t=0 处加一个 ±400ms 窗口外离群样本抬高 motionStd（避免 verdict 落到 stationary），
        // 600ms 峰窗口内仍全是 10.0，amplitude 恰为 0.49。
        val a = GaitRules.analyze(
            withSpikes(mapOf(0L to 20.0, 600L to 10.49), 1400L, base = 10.0),
        )!!
        assertEquals(0, a.stepCount)
        assertEquals("no_steps", a.verdict)
    }

    /* ----------------------- ±400ms baseline window --------------------- */

    @Test fun baselineWindowExcludesSamplesBeyond400ms() {
        val a = GaitRules.analyze(
            withSpikes(mapOf(0L to 12.0, 5000L to 11.0), 10000L, dtMs = 500L, base = 10.0),
        )!!
        assertEquals(21, a.sampleCount)
        assertEquals(0, a.stepCount)
        assertEquals("no_steps", a.verdict)
    }

    @Test fun baselineWindowIncludesSampleAtExactly400ms() {
        val samples = baselineSignal(10000L, dtMs = 500L, base = 10.0).toMutableList()
        samples[0] = GaitSample(0L, 12.0, 0.0, 0.0)
        val idx5000 = samples.indexOfFirst { it.tMs == 5000L }
        samples[idx5000] = GaitSample(5000L, 11.0, 0.0, 0.0)
        samples.add(
            samples.indexOfFirst { it.tMs > 4600L },
            GaitSample(4600L, 10.0, 0.0, 0.0),
        )
        val a = GaitRules.analyze(samples)!!
        assertEquals(1, a.stepCount)
        assertEquals("insufficient_steps", a.verdict)
    }

    @Test fun baselineWindowIncludesSampleAtExactlyPlus400ms() {
        val samples = baselineSignal(10000L, dtMs = 500L, base = 10.0).toMutableList()
        samples[0] = GaitSample(0L, 12.0, 0.0, 0.0)
        val idx5000 = samples.indexOfFirst { it.tMs == 5000L }
        samples[idx5000] = GaitSample(5000L, 11.0, 0.0, 0.0)
        samples.add(
            samples.indexOfFirst { it.tMs > 5400L },
            GaitSample(5400L, 10.0, 0.0, 0.0),
        )
        val a = GaitRules.analyze(samples)!!
        assertEquals(1, a.stepCount)
    }

    @Test fun baselineWindowExcludesSampleBeyondPlus400ms() {
        val samples = baselineSignal(10000L, dtMs = 500L, base = 10.0).toMutableList()
        samples[0] = GaitSample(0L, 12.0, 0.0, 0.0)
        val idx5000 = samples.indexOfFirst { it.tMs == 5000L }
        samples[idx5000] = GaitSample(5000L, 11.0, 0.0, 0.0)
        samples.add(
            samples.indexOfFirst { it.tMs > 5401L },
            GaitSample(5401L, 10.0, 0.0, 0.0),
        )
        val a = GaitRules.analyze(samples)!!
        assertEquals(0, a.stepCount)
        assertEquals("no_steps", a.verdict)
    }

    /* --------------------------- motionStd boundary --------------------- */

    @Test fun motionStdExactlyQuarterNotStationary() {
        val samples = ArrayList<GaitSample>()
        for (i in 0 until 200) {
            val m = if (i % 2 == 0) 9.75 else 10.25
            samples.add(GaitSample(i * 10L, m, 0.0, 0.0))
        }
        val a = GaitRules.analyze(samples)!!
        assertEquals(0.25, a.motionStd, 1e-9)
        assertEquals(0, a.stepCount)
        assertEquals("no_steps", a.verdict)
    }

    /* ----------------------------- bad input ---------------------------- */

    @Test fun badSamplesSkipped() {
        val clean = sineSamples(100.0, 12)
        val cleanA = GaitRules.analyze(clean)!!
        val dirty = ArrayList<GaitSample>(clean)
        dirty.add(GaitSample(clean.last().tMs + 20L, Double.NaN, 0.0, 0.0))
        dirty.add(GaitSample(clean.last().tMs + 40L, Double.POSITIVE_INFINITY, 0.0, 0.0))
        dirty.add(GaitSample(clean.last().tMs + 60L, 0.1, 0.0, 0.0))
        dirty.add(GaitSample(clean.last().tMs + 80L, 100.0, 0.0, 0.0))
        val a = GaitRules.analyze(dirty)!!
        assertEquals(cleanA.stepCount, a.stepCount)
        assertEquals(cleanA.sampleCount, a.sampleCount)
        assertEquals(cleanA.spanMs, a.spanMs)
    }

    @Test fun outOfOrderSkipped() {
        val spikes = (0 until 6).associate { (300L + it * 600L) to 11.0 }
        val clean = withSpikes(spikes, 3600L)
        val cleanA = GaitRules.analyze(clean)!!
        val dirty = ArrayList<GaitSample>(clean)
        dirty.add(GaitSample(700L, 20.0, 0.0, 0.0))
        val a = GaitRules.analyze(dirty)!!
        assertEquals(cleanA.stepCount, a.stepCount)
        assertEquals(cleanA.sampleCount, a.sampleCount)
        assertEquals(cleanA.spanMs, a.spanMs)
    }

    @Test fun outOfOrderMidSkipped() {
        val spikes = (0 until 6).associate { (300L + it * 600L) to 11.0 }
        val clean = withSpikes(spikes, 3600L)
        val cleanA = GaitRules.analyze(clean)!!
        val dirty = ArrayList<GaitSample>()
        var inserted = false
        for (s in clean) {
            if (!inserted && s.tMs >= 820L) {
                dirty.add(GaitSample(700L, 20.0, 0.0, 0.0))
                inserted = true
            }
            dirty.add(s)
        }
        val a = GaitRules.analyze(dirty)!!
        assertEquals(cleanA.stepCount, a.stepCount)
        assertEquals(cleanA.sampleCount, a.sampleCount)
        assertEquals(cleanA.spanMs, a.spanMs)
        assertEquals(cleanA.cadenceSpm!!, a.cadenceSpm!!, 1e-9)
        assertEquals(cleanA.intervalMeanMs!!, a.intervalMeanMs!!, 1e-9)
    }

    @Test fun tooFewSamplesNull() {
        val samples = ArrayList<GaitSample>()
        var t = 0L
        while (t <= 1800L) {
            samples.add(GaitSample(t, 9.81, 0.0, 0.0))
            t += 100L
        }
        assertEquals(19, samples.size)
        assertNull(GaitRules.analyze(samples))
    }

    @Test fun shortSpanNull() {
        val samples = ArrayList<GaitSample>()
        var t = 0L
        while (t <= 885L) {
            samples.add(GaitSample(t, 9.81, 0.0, 0.0))
            t += 15L
        }
        assertNull(GaitRules.analyze(samples))
    }

    @Test fun emptyListNull() {
        assertNull(GaitRules.analyze(emptyList()))
    }

    @Test fun allBadSamplesNull() {
        val samples = ArrayList<GaitSample>()
        var t = 0L
        while (t <= 2000L) {
            samples.add(GaitSample(t, 0.1, 0.0, 0.0))
            t += 20L
        }
        assertNull(GaitRules.analyze(samples))
    }

    @Test fun sampleCountExcludesBad() {
        val clean = sineSamples(100.0, 12)
        val dirty = ArrayList<GaitSample>(clean)
        dirty.add(GaitSample(clean.last().tMs + 20L, 0.2, 0.0, 0.0))
        dirty.add(GaitSample(clean.last().tMs + 40L, 70.0, 0.0, 0.0))
        val a = GaitRules.analyze(dirty)!!
        assertEquals(clean.size, a.sampleCount)
    }

    /* --------------------------- interval stats ------------------------- */

    @Test fun equalIntervalStats() {
        val spikes = (0 until 6).associate { (300L + it * 600L) to 11.0 }
        val a = GaitRules.analyze(withSpikes(spikes, 3600L))!!
        assertEquals(600.0, a.intervalMeanMs!!, 1e-9)
        assertEquals(0.0, a.intervalStdMs!!, 1e-9)
        assertEquals(0.0, a.intervalCv!!, 1e-9)
        assertEquals(600L, a.intervalMinMs)
        assertEquals(600L, a.intervalMaxMs)
    }

    @Test fun variableIntervalPopulationStd() {
        val times = listOf(300L, 700L, 1300L, 2100L)
        val spikes = times.associateWith { 11.0 }
        val a = GaitRules.analyze(withSpikes(spikes, 2400L))!!
        assertEquals(4, a.stepCount)
        assertEquals(600.0, a.intervalMeanMs!!, 1e-9)
        val expectedStd = sqrt(80000.0 / 3.0)
        assertEquals(expectedStd, a.intervalStdMs!!, 1e-6)
        assertEquals(expectedStd / 600.0, a.intervalCv!!, 1e-9)
        assertEquals(400L, a.intervalMinMs)
        assertEquals(800L, a.intervalMaxMs)
    }

    @Test fun cadenceFromFirstLastStepSpan() {
        val a = GaitRules.analyze(withSpikes(mapOf(300L to 11.0, 900L to 11.0), 1400L))!!
        assertEquals(100.0, a.cadenceSpm!!, 1e-9)
    }

    /* -------------------------- amplitude / std ------------------------- */

    @Test fun amplitudeStatsSine() {
        val a = GaitRules.analyze(sineSamples(100.0, 12, amp = 2.0))!!
        assertNotNull(a.amplitudeMean)
        assertNotNull(a.amplitudeMax)
        assertTrue(a.amplitudeMean!! > 0.5)
        assertTrue(a.amplitudeMean!! < 5.0)
        assertTrue(a.amplitudeMax!! > 1.0)
        assertTrue(a.amplitudeMax!! < 5.0)
    }

    @Test fun amplitudeMeanLeMax() {
        val a = GaitRules.analyze(sineSamples(120.0, 12, amp = 1.5))!!
        assertTrue(a.amplitudeMean!! <= a.amplitudeMax!!)
    }

    @Test fun motionStdSine() {
        val a = GaitRules.analyze(sineSamples(100.0, 12, amp = 2.0))!!
        assertEquals(2.0 / sqrt(2.0), a.motionStd, 0.1)
    }

    @Test fun effectiveRateHzComputed() {
        val a = GaitRules.analyze(baselineSignal(2000, dtMs = 20L))!!
        assertEquals(101, a.sampleCount)
        assertEquals(2000L, a.spanMs)
        assertEquals(50.0, a.effectiveRateHz!!, 1e-6)
    }

    /* --------------------------- regularityFor -------------------------- */

    @Test fun regularityForStepCountBelow6Unknown() {
        assertEquals("unknown", GaitRules.regularityFor(5, 0.0))
        assertEquals("unknown", GaitRules.regularityFor(0, 0.0))
    }

    @Test fun regularityForNullCvUnknown() {
        assertEquals("unknown", GaitRules.regularityFor(6, null))
    }

    @Test fun regularityForRegularBoundary() {
        assertEquals("regular", GaitRules.regularityFor(6, 0.15))
    }

    @Test fun regularityForSomewhatBoundaries() {
        assertEquals("somewhat_irregular", GaitRules.regularityFor(6, 0.150001))
        assertEquals("somewhat_irregular", GaitRules.regularityFor(6, 0.35))
    }

    @Test fun regularityForIrregularBoundary() {
        assertEquals("irregular", GaitRules.regularityFor(6, 0.350001))
    }

    /* ----------------------------- verdictText -------------------------- */

    @Test fun verdictTextStationary() {
        val s = GaitRules.verdictText("stationary", null, 0)
        assertTrue(s.contains("几乎静止"))
        assertTrue(s.contains("未检测到步伐"))
    }

    @Test fun verdictTextNoSteps() {
        val s = GaitRules.verdictText("no_steps", null, 0)
        assertTrue(s.contains("有运动但未检测到清晰步伐"))
    }

    @Test fun verdictTextInsufficient() {
        val s = GaitRules.verdictText("insufficient_steps", null, 3)
        assertTrue(s.contains("只检测到 3 步"))
        assertTrue(s.contains("不足 6 步"))
        assertTrue(s.contains("无法给出步频判定"))
    }

    @Test fun verdictTextIrregular() {
        val s = GaitRules.verdictText("irregular", 90.0, 8)
        assertTrue(s.contains("步频节律不规整"))
        assertTrue(s.contains("0.35"))
    }

    @Test fun verdictTextSlow() {
        val s = GaitRules.verdictText("slow", 65.44, 10)
        assertTrue(s.contains("步/分"))
        assertTrue(s.contains("慢走"))
        assertTrue(s.contains("65.4"))
    }

    @Test fun verdictTextWalking() {
        val s = GaitRules.verdictText("walking", 100.0, 10)
        assertTrue(s.contains("步/分"))
        assertTrue(s.contains("常速步行"))
        assertTrue(s.contains("100.0"))
    }

    @Test fun verdictTextBrisk() {
        val s = GaitRules.verdictText("brisk", 150.0, 10)
        assertTrue(s.contains("步/分"))
        assertTrue(s.contains("快走"))
        assertTrue(s.contains("150.0"))
    }

    @Test fun verdictTextRunning() {
        val s = GaitRules.verdictText("running", 180.0, 10)
        assertTrue(s.contains("步/分"))
        assertTrue(s.contains("跑步"))
        assertTrue(s.contains("180.0"))
    }

    @Test fun verdictTextNullCadenceNoDigits() {
        val s = GaitRules.verdictText("slow", null, 0)
        assertFalse(s.contains("null"))
        assertTrue(s.none { it.isDigit() })
        assertTrue(s.contains("步/分"))
        assertTrue(s.contains("慢走"))
    }

    /* ---------------------------- regularityText ------------------------ */

    @Test fun regularityTextRegular() {
        assertTrue(GaitRules.regularityText("regular").contains("节律规整"))
    }

    @Test fun regularityTextSomewhat() {
        assertTrue(GaitRules.regularityText("somewhat_irregular").contains("节律略不规整"))
    }

    @Test fun regularityTextIrregular() {
        assertTrue(GaitRules.regularityText("irregular").contains("节律不规整"))
    }

    @Test fun regularityTextUnknown() {
        assertTrue(GaitRules.regularityText("unknown").contains("无法判断节律"))
    }

    /* -------------------------------- guide ----------------------------- */

    @Test fun guideStationary() {
        val s = GaitRules.guide("stationary", "unknown")
        assertTrue(s.contains("手持手机"))
        assertTrue(s.contains("裤袋"))
        assertTrue(s.contains("10 秒"))
    }

    @Test fun guideNoSteps() {
        val s = GaitRules.guide("no_steps", "unknown")
        assertTrue(s.contains("手持手机"))
        assertTrue(s.contains("裤袋"))
    }

    @Test fun guideInsufficient() {
        val s = GaitRules.guide("insufficient_steps", "unknown")
        assertTrue(s.contains("多走几步"))
        assertTrue(s.contains("连续"))
    }

    @Test fun guideIrregular() {
        val s = GaitRules.guide("irregular", "irregular")
        assertTrue(s.contains("停顿"))
        assertTrue(s.contains("匀速"))
        assertTrue(s.contains("变速"))
        assertTrue(s.contains("看手机"))
    }

    @Test fun guideOther() {
        val s = GaitRules.guide("walking", "regular")
        assertTrue(s.contains("位置"))
        assertTrue(s.contains("振幅"))
        assertTrue(s.contains("手持/裤袋/背包"))
        assertTrue(s.contains("复测"))
    }

    @Test fun guideIncludesRegularityHint() {
        val s = GaitRules.guide("walking", "somewhat_irregular")
        assertTrue(s.contains("节律略不规整"))
    }

    /* -------------------------------- LIMITS ---------------------------- */

    @Test fun limitsSizeSeven() {
        assertEquals(7, GaitRules.LIMITS.size)
    }

    @Test fun limitsKeywords() {
        val l = GaitRules.LIMITS
        assertTrue(l[0].contains("加速度计") && l[0].contains("左右脚") && l[0].contains("医学步态"))
        assertTrue(l[1].contains("intervalCv") && l[1].contains("停顿"))
        assertTrue(l[2].contains("位置") && l[2].contains("振幅"))
        assertTrue(l[3].contains("对拍") && l[3].contains("精度"))
        assertTrue(l[4].contains("误判") && l[4].contains("证据"))
        assertTrue(l[5].contains("步幅") && l[5].contains("距离") && l[5].contains("卡路里"))
        assertTrue(l[6].contains("趣味") && l[6].contains("医疗"))
    }

    /* -------------------------------- round ----------------------------- */

    @Test fun round1Examples() {
        assertEquals(1.3, GaitRules.round1(1.26), 1e-9)
        assertEquals(1.2, GaitRules.round1(1.24), 1e-9)
    }

    @Test fun round2Examples() {
        assertEquals(1.24, GaitRules.round2(1.236), 1e-9)
        assertEquals(1.23, GaitRules.round2(1.234), 1e-9)
    }

    @Test fun round3Examples() {
        assertEquals(1.235, GaitRules.round3(1.2346), 1e-9)
        assertEquals(1.234, GaitRules.round3(1.2344), 1e-9)
    }

    @Test fun roundHalfUpBoundary() {
        assertEquals(0.1, GaitRules.round1(0.05), 1e-9)
        assertEquals(0.01, GaitRules.round2(0.005), 1e-9)
    }

    @Test fun roundNegativeExamples() {
        assertEquals(-1.3, GaitRules.round1(-1.26), 1e-9)
        assertEquals(-1.24, GaitRules.round2(-1.236), 1e-9)
    }
}
