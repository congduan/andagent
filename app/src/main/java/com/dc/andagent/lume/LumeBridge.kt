package com.dc.andagent.lume

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.webkit.JavascriptInterface
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated native bridge for LumePlaygroundActivity.
 *
 * Exposes a minimal, non-privileged surface to Lume playground pages so the
 * WebView stays strictly separated from AgentBridge and main chat tools.
 * This initial needle validates JS <-> Kotlin round-trips only.
 */
class LumeBridge(
    private val context: Context,
    private val vibratorRunner: (Long) -> Boolean = { ms -> defaultVibrate(context, ms) },
    private val batteryReader: () -> Int = { defaultReadBatteryLevel(context) },
) {
    private val vibrateCount = AtomicInteger(0)
    private val lastVibrateMs = AtomicLong(0L)

    /** Returns a small JSON handshake proving the JS <-> Kotlin bridge is alive. */
    @JavascriptInterface
    fun ping(): String = """{"ok":true,"bridge":"lume","version":$BRIDGE_VERSION}"""

    /**
     * Triggers a short haptic pulse in milliseconds (clamped to 1..500 ms).
     * Returns true when the native vibrator call succeeded, false otherwise.
     */
    @JavascriptInterface
    fun vibrate(durationMs: Int): Boolean {
        if (durationMs <= 0) return false
        val clamped = durationMs.coerceIn(MIN_VIBRATE_MS, MAX_VIBRATE_MS).toLong()
        val ok = runCatching { vibratorRunner(clamped) }.getOrDefault(false)
        if (ok) {
            vibrateCount.incrementAndGet()
            lastVibrateMs.set(clamped)
        }
        return ok
    }

    /**
     * Returns current Android battery percentage (0..100), or -1 if unavailable.
     */
    @JavascriptInterface
    fun getBatteryLevel(): Int {
        val raw = runCatching { batteryReader() }.getOrDefault(-1)
        return if (raw in 0..100) raw else -1
    }

    internal fun recordedVibrateCount(): Int = vibrateCount.get()

    internal fun recordedLastVibrateMs(): Long = lastVibrateMs.get()

    companion object {
        const val JS_NAME = "LumeBridge"
        const val BRIDGE_VERSION = 1
        const val MIN_VIBRATE_MS = 1
        const val MAX_VIBRATE_MS = 500

        private fun defaultVibrate(context: Context, durationMs: Long): Boolean {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return false
            if (!vibrator.hasVibrator()) return false
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            return true
        }

        private fun defaultReadBatteryLevel(context: Context): Int {
            val manager = context.getSystemService(BatteryManager::class.java)
            if (manager != null) {
                val cap = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (cap in 0..100) return cap
            }
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return -1
            val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return -1
            return ((level * 100) / scale).coerceIn(0, 100)
        }
    }
}
