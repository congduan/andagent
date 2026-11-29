package com.dc.andagent.lume

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LumeBridgeTest {

    private fun appContext(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun pingReturnsExpectedJsonHandshake() {
        val bridge = LumeBridge(appContext())
        assertEquals("""{"ok":true,"bridge":"lume","version":1}""", bridge.ping())
    }

    @Test
    fun vibrateClampsDurationAndRecordsCalls() {
        val recorded = mutableListOf<Long>()
        val bridge = LumeBridge(
            context = appContext(),
            vibratorRunner = { ms ->
                recorded += ms
                true
            },
        )

        assertFalse(bridge.vibrate(0))
        assertFalse(bridge.vibrate(-15))
        assertEquals(0, bridge.recordedVibrateCount())

        assertTrue(bridge.vibrate(15))
        assertTrue(bridge.vibrate(2000))
        assertEquals(listOf(15L, 500L), recorded)
        assertEquals(2, bridge.recordedVibrateCount())
        assertEquals(500L, bridge.recordedLastVibrateMs())
    }

    @Test
    fun vibrateSwallowsExceptionsAndReturnsFalse() {
        val bridge = LumeBridge(
            context = appContext(),
            vibratorRunner = { throw SecurityException("no vibrator") },
        )
        assertFalse(bridge.vibrate(25))
        assertEquals(0, bridge.recordedVibrateCount())
    }

    @Test
    fun getBatteryLevelValidatesRangeAndHandlesFailures() {
        val okBridge = LumeBridge(appContext(), batteryReader = { 87 })
        assertEquals(87, okBridge.getBatteryLevel())

        val outOfRange = LumeBridge(appContext(), batteryReader = { 150 })
        assertEquals(-1, outOfRange.getBatteryLevel())

        val failing = LumeBridge(appContext(), batteryReader = { error("sensor fail") })
        assertEquals(-1, failing.getBatteryLevel())
    }

    @Test
    fun buildLaunchUrlSanitizesAppParameter() {
        assertEquals(
            LumePlaygroundActivity.ENTRY_URL,
            LumePlaygroundActivity.buildLaunchUrl(null),
        )
        assertEquals(
            LumePlaygroundActivity.ENTRY_URL,
            LumePlaygroundActivity.buildLaunchUrl("  "),
        )
        assertEquals(
            "${LumePlaygroundActivity.ENTRY_URL}?app=watchface",
            LumePlaygroundActivity.buildLaunchUrl("watchface"),
        )
        assertEquals(
            "${LumePlaygroundActivity.ENTRY_URL}?app=games_2048",
            LumePlaygroundActivity.buildLaunchUrl(" games_2048 "),
        )
        assertEquals(
            LumePlaygroundActivity.ENTRY_URL,
            LumePlaygroundActivity.buildLaunchUrl("../evil?x=1"),
        )
        assertEquals(
            LumePlaygroundActivity.ENTRY_URL,
            LumePlaygroundActivity.buildLaunchUrl("counter#alert(1)"),
        )
    }
}
