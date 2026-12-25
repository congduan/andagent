package com.dc.andagent.widget.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Pure JVM rules shared by WidgetSpec validation, rendering and sizing. */
object WidgetNodeRules {
    const val MAX_SERIES_POINTS = 60
    /** Chart samples outside ±MAX_SERIES_ABS are dropped; mirrored by web parseSeries. */
    const val MAX_SERIES_ABS = 1e9
    /** Upper bound of decoded pixels for IMAGE nodes; larger images get a bigger inSampleSize. */
    const val MAX_DECODE_PIXELS = 2_000_000L
    const val GAUGE_START_DEGREES = 135f
    const val GAUGE_MAX_SWEEP = 270f

    /**
     * ASCII whitespace set shared with the web preview. JVM `\s` / Kotlin `Char.isWhitespace` / JS `\s`
     * disagree on NBSP, U+001C..U+001F and U+FEFF, which would let the preview accept a spec that
     * SpecCodec later rejects.
     */
    private const val ASCII_WHITESPACE = " \t\n\r\u000B\u000C"
    private val seriesSplit = Regex("[,\t\n\r\u000B\u000C ]+")
    /** Same decimal-number grammar as web parseSeries; rejects 0x10 / NaN / Infinity tokens on both sides. */
    private val seriesToken = Regex("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?")

    fun imageUriAllowed(uri: String?): Boolean {
        if (uri == null || uri.isEmpty() || uri.length > 2048) return false
        if (uri.any { it in ASCII_WHITESPACE }) return false
        if (!uri.contains("://")) return false
        val scheme = uri.substringBefore(':').lowercase()
        if (scheme != "content" && scheme != "android.resource") return false
        return uri.substringAfter("://").isNotEmpty()
    }

    fun effectiveHeight(type: NodeType, height: Int): Int {
        if (height > 0) return height
        return when (type) {
            NodeType.IMAGE -> 64
            NodeType.GAUGE -> 48
            NodeType.CHART -> 32
            else -> 0
        }
    }

    fun parseSeries(raw: String?): List<Double> {
        if (raw == null) return emptyList()
        return raw.split(seriesSplit)
            .filter { seriesToken.matches(it) }
            .mapNotNull { it.toDoubleOrNull() }
            .filter { it.isFinite() && abs(it) <= MAX_SERIES_ABS }
            .takeLast(MAX_SERIES_POINTS)
    }

    fun polyline(series: List<Double>, width: Float, height: Float, inset: Float): List<Pair<Float, Float>> {
        val values = series.filter { it.isFinite() }
        if (values.isEmpty()) return emptyList()
        val w = width.coerceAtLeast(1f).toDouble()
        val h = height.coerceAtLeast(1f).toDouble()
        val pad = inset.toDouble().coerceIn(0.0, min(w, h) / 2.0)
        if (values.size == 1) return listOf((w / 2.0).toFloat() to (h / 2.0).toFloat())
        val minValue = values.min()
        val maxValue = values.max()
        val span = maxValue - minValue
        val innerW = w - 2.0 * pad
        val innerH = h - 2.0 * pad
        val lastIndex = values.size - 1
        return values.mapIndexed { i, v ->
            // Double math keeps coordinates finite even for extreme inputs near Float.MAX_VALUE.
            val x = pad + i * innerW / lastIndex
            val y = if (span == 0.0) h / 2.0 else h - pad - (v - minValue) * innerH / span
            x.toFloat() to y.toFloat()
        }
    }

    fun gaugeSweep(value: Int): Float = value.coerceIn(0, 100) * (GAUGE_MAX_SWEEP / 100f)

    fun decodeSampleSize(
        srcW: Int,
        srcH: Int,
        targetW: Int,
        targetH: Int,
        maxPixels: Long = MAX_DECODE_PIXELS
    ): Int {
        if (srcW <= 0 || srcH <= 0 || targetW <= 0 || targetH <= 0) return 1
        // Double math: Float overflowing to Infinity here would spin the loop below forever.
        val ratio = min(srcW.toDouble() / targetW, srcH.toDouble() / targetH)
        var sample = 1
        while (sample < (1 shl 28) && sample.toDouble() * 2 <= ratio) sample *= 2
        // Extreme aspect ratios can keep the smaller-dimension ratio tiny while total pixels explode.
        while (maxPixels > 0 && sample < (1 shl 28)) {
            // Ceiling division: a non-empty decoded side is at least 1px even when the source side < sample.
            val w = (srcW.toLong() + sample - 1) / sample
            val h = (srcH.toLong() + sample - 1) / sample
            val pixels = w * h
            if (pixels <= maxPixels) break
            sample *= 2
        }
        return sample
    }
}
