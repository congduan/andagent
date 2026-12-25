package com.dc.andagent.widget

import com.dc.andagent.widget.model.Binding
import com.dc.andagent.widget.model.Bindings
import com.dc.andagent.widget.model.DataSnapshot
import com.dc.andagent.widget.model.NodeType
import com.dc.andagent.widget.model.VisibilityRule
import com.dc.andagent.widget.model.WidgetNode
import com.dc.andagent.widget.model.WidgetNodeRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class WidgetNodeRulesTest {
    @Test fun imageUriAllowsContentAndResource() {
        assertTrue(WidgetNodeRules.imageUriAllowed("content://com.example/images/1"))
        assertTrue(WidgetNodeRules.imageUriAllowed("android.resource://com.dc.andagent/drawable/ic_stat_andagent"))
    }

    @Test fun imageUriRejectsDisallowedSchemes() {
        assertFalse(WidgetNodeRules.imageUriAllowed("https://example.com/a.png"))
        assertFalse(WidgetNodeRules.imageUriAllowed("http://example.com/a.png"))
        assertFalse(WidgetNodeRules.imageUriAllowed("file:///etc/passwd"))
        assertFalse(WidgetNodeRules.imageUriAllowed("javascript:alert(1)"))
    }

    @Test fun imageUriRejectsMissingOrMalformedInput() {
        assertFalse(WidgetNodeRules.imageUriAllowed(null))
        assertFalse(WidgetNodeRules.imageUriAllowed(""))
        assertFalse(WidgetNodeRules.imageUriAllowed("content://"))
        assertFalse(WidgetNodeRules.imageUriAllowed("content://a b"))
        assertFalse(WidgetNodeRules.imageUriAllowed("content://" + "a".repeat(2040)))
        assertFalse(WidgetNodeRules.imageUriAllowed("content:/single"))
    }

    @Test fun effectiveHeightUsesDefaultsAndExplicitValue() {
        assertEquals(64, WidgetNodeRules.effectiveHeight(NodeType.IMAGE, 0))
        assertEquals(48, WidgetNodeRules.effectiveHeight(NodeType.GAUGE, 0))
        assertEquals(32, WidgetNodeRules.effectiveHeight(NodeType.CHART, 0))
        assertEquals(0, WidgetNodeRules.effectiveHeight(NodeType.TEXT, 0))
        assertEquals(100, WidgetNodeRules.effectiveHeight(NodeType.IMAGE, 100))
        assertEquals(24, WidgetNodeRules.effectiveHeight(NodeType.GAUGE, 24))
    }

    @Test fun parseSeriesHandlesSeparatorsAndInvalidTokens() {
        assertEquals(listOf(1.0, 2.0, 3.5), WidgetNodeRules.parseSeries("1, 2\n3.5"))
        assertEquals(listOf(1.0, 2.0, 3.0), WidgetNodeRules.parseSeries(" 1,,abc, 2 ,3 "))
        assertEquals(emptyList<Double>(), WidgetNodeRules.parseSeries(""))
        assertEquals(emptyList<Double>(), WidgetNodeRules.parseSeries(null))
        // Token grammar matches web: hex/binary/underscore literals are rejected, decimals are not.
        assertEquals(listOf(0.5, 5.0), WidgetNodeRules.parseSeries("0x10 1_0 .5 5."))
    }

    @Test fun parseSeriesDropsNonFiniteValues() {
        assertEquals(listOf(1.0, 2.0), WidgetNodeRules.parseSeries("1 NaN Infinity -Infinity 2"))
    }

    @Test fun parseSeriesDropsOutOfRangeValues() {
        assertEquals(
            listOf(1.0, 1e9, -1e9, 2.0),
            WidgetNodeRules.parseSeries("1 1e40 -1e40 1e9 -1e9 1000000001 2")
        )
        assertTrue(WidgetNodeRules.parseSeries("1e999").isEmpty())
    }

    @Test fun parseSeriesKeepsDoublePrecisionForPolyline() {
        val series = WidgetNodeRules.parseSeries("100000000,100000001,100000002")
        assertEquals(3, series.size)
        assertTrue(series[0] < series[1] && series[1] < series[2])
        val points = WidgetNodeRules.polyline(series, 100f, 32f, 2f)
        assertTrue(points[0].second > points[1].second && points[1].second > points[2].second)
    }

    @Test fun parseSeriesKeepsLastSixtyPoints() {
        val raw = (1..80).joinToString(",")
        val parsed = WidgetNodeRules.parseSeries(raw)
        assertEquals(WidgetNodeRules.MAX_SERIES_POINTS, parsed.size)
        assertEquals(21.0, parsed.first(), 0.0)
        assertEquals(80.0, parsed.last(), 0.0)
    }

    @Test fun polylineEmptySeriesIsEmpty() {
        assertTrue(WidgetNodeRules.polyline(emptyList<Double>(), 100f, 32f, 2f).isEmpty())
    }

    @Test fun polylineSinglePointIsCentered() {
        assertEquals(listOf(50f to 16f), WidgetNodeRules.polyline(listOf(7.0), 100f, 32f, 2f))
    }

    @Test fun polylineConstantSeriesUsesMiddleLine() {
        val points = WidgetNodeRules.polyline(listOf(5.0, 5.0, 5.0), 100f, 32f, 2f)
        assertEquals(3, points.size)
        assertTrue(points.all { it.second == 16f })
    }

    @Test fun polylineIncreasingSeriesEndpointsAndMonotonic() {
        val points = WidgetNodeRules.polyline(listOf(1.0, 2.0, 3.0, 9.0), 100f, 32f, 2f)
        assertEquals(4, points.size)
        assertEquals(2f, points.first().first, 0.001f)
        assertEquals(98f, points.last().first, 0.001f)
        assertEquals(30f, points.first().second, 0.001f)
        assertEquals(2f, points.last().second, 0.001f)
        for (i in 1 until points.size) {
            assertTrue(points[i].first > points[i - 1].first)
            assertTrue(points[i].second < points[i - 1].second)
        }
    }

    @Test fun polylineClampsInsetAndNonPositiveDimensions() {
        val points = WidgetNodeRules.polyline(listOf(1.0, 2.0), 10f, 4f, 50f)
        assertEquals(2f, points.first().first, 0.001f)
        assertEquals(8f, points.last().first, 0.001f)
        assertTrue(points.all { it.first.isFinite() && it.second.isFinite() })
        val tiny = WidgetNodeRules.polyline(listOf(1.0, 2.0), -5f, 0f, -3f)
        assertTrue(tiny.all { it.first.isFinite() && it.second.isFinite() })
        assertTrue(tiny.all { it.first in 0f..1f && it.second in 0f..1f })
    }

    @Test fun polylineExtremeFiniteValuesStayFiniteAndInBounds() {
        val points = WidgetNodeRules.polyline(listOf(-3e38, 3e38), 100f, 32f, 2f)
        assertEquals(2, points.size)
        assertTrue(points.all { it.first.isFinite() && it.second.isFinite() })
        assertTrue(points.all { it.first in 0f..100f && it.second in 0f..32f })
        assertEquals(2f, points.first().first, 0.001f)
        assertEquals(98f, points.last().first, 0.001f)
    }

    @Test fun gaugeSweepMapsAndClampsValue() {
        assertEquals(0f, WidgetNodeRules.gaugeSweep(0), 0.001f)
        assertEquals(67.5f, WidgetNodeRules.gaugeSweep(25), 0.001f)
        assertEquals(135f, WidgetNodeRules.gaugeSweep(50), 0.001f)
        assertEquals(270f, WidgetNodeRules.gaugeSweep(100), 0.001f)
        assertEquals(0f, WidgetNodeRules.gaugeSweep(-10), 0.001f)
        assertEquals(270f, WidgetNodeRules.gaugeSweep(150), 0.001f)
    }

    @Test fun decodeSampleSizePowersOfTwo() {
        assertEquals(1, WidgetNodeRules.decodeSampleSize(100, 100, 100, 100))
        assertEquals(4, WidgetNodeRules.decodeSampleSize(400, 400, 100, 100))
        assertEquals(2, WidgetNodeRules.decodeSampleSize(300, 300, 100, 100))
    }

    @Test fun decodeSampleSizeHandlesLargeAndInvalidInputs() {
        assertEquals(64, WidgetNodeRules.decodeSampleSize(10000, 10000, 100, 100))
        assertEquals(1, WidgetNodeRules.decodeSampleSize(0, 100, 100, 100))
        assertEquals(1, WidgetNodeRules.decodeSampleSize(100, -1, 100, 100))
        assertEquals(1, WidgetNodeRules.decodeSampleSize(100, 100, 0, 100))
    }

    @Test fun decodeSampleSizeHonorsPixelBudgetForExtremeAspectRatio() {
        // 100 x 100000: the smaller-dimension ratio is 1, but 10M pixels exceed the 2M budget.
        assertEquals(4, WidgetNodeRules.decodeSampleSize(100, 100000, 100, 100))
        assertEquals(1, WidgetNodeRules.decodeSampleSize(100, 100000, 100, 100, maxPixels = 0))
        assertEquals(8, WidgetNodeRules.decodeSampleSize(100, 100000, 100, 100, maxPixels = 200_000))
        // ceil(1 / sample) stays 1px, so a 1px-wide strip must still be sampled by pixel budget.
        assertEquals(8, WidgetNodeRules.decodeSampleSize(1, 10_000_000, 100, 100))
    }

    @Test fun progressBindingFallsBackForNonFiniteData() {
        val node = WidgetNode(NodeType.GAUGE, value = 40, binding = Binding.DATA, source = "s", field = "v")
        fun snapshot(raw: String) = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("v" to raw)))
        assertEquals(40, Bindings.progress(node, snapshot("NaN")))
        assertEquals(40, Bindings.progress(node, snapshot("Infinity")))
        assertEquals(40, Bindings.progress(node, snapshot("-Infinity")))
        assertEquals(40, Bindings.progress(node, snapshot("1e999")))
        assertEquals(40, Bindings.progress(node, snapshot("abc")))
        assertEquals(37, Bindings.progress(node, snapshot("37")))
        assertEquals(100, Bindings.progress(node, snapshot("150")))
        assertEquals(0, Bindings.progress(node, snapshot("-5")))
    }

    @Test fun whitespaceContractMatchesWebAsciiSet() {
        // NBSP / U+001C / U+FEFF are not ASCII whitespace: web accepts them in a URI too, so both sides agree.
        assertTrue(WidgetNodeRules.imageUriAllowed("content://a/\u00a0"))
        assertTrue(WidgetNodeRules.imageUriAllowed("content://a/\u001c"))
        assertTrue(WidgetNodeRules.imageUriAllowed("content://a/\ufeff"))
        // The shared ASCII set (incl. VT / FF) is rejected on both sides.
        assertFalse(WidgetNodeRules.imageUriAllowed("content://a/\u000b"))
        assertFalse(WidgetNodeRules.imageUriAllowed("content://a/\u000c"))
        // Series split on the same set: VT separates, NBSP does not (leaving "2\u00a03" an invalid token).
        assertEquals(listOf(1.0, 2.0), WidgetNodeRules.parseSeries("1\u000b2"))
        assertEquals(listOf(1.0, 4.0), WidgetNodeRules.parseSeries("1,2\u00a03,4"))
        assertEquals(emptyList<Double>(), WidgetNodeRules.parseSeries("1\u00a02"))
    }

    @Test fun decodeSampleSizeCapsExtremeRatios() {
        // Float ratio would overflow to Infinity here; the capped Double loop must stay bounded.
        assertEquals(1 shl 28, WidgetNodeRules.decodeSampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 1, 1))
        assertEquals(1, WidgetNodeRules.decodeSampleSize(1, 1, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    private fun visible(op: String, value: String, actual: String?): Boolean {
        val node = WidgetNode(NodeType.TEXT, visibleIf = VisibilityRule("s", "f", op, value))
        val sources = if (actual == null) emptyMap() else mapOf("s" to mapOf("f" to actual))
        return WidgetNodeRules.isVisible(node, DataSnapshot(LocalDate.now(), 50, sources))
    }

    @Test fun visibilityEqNeComparesNumbersNumericallyAndStringsRaw() {
        assertTrue(visible("eq", "20", "20.0"))
        assertTrue(visible("eq", "1e2", "100"))
        assertTrue(visible("eq", "0", "-0"))
        assertTrue(visible("eq", "-0.0", "0"))
        assertFalse(visible("eq", "20", "20.1"))
        assertTrue(visible("ne", "20", "20.0") == false)
        assertTrue(visible("ne", "20", "21"))
        assertTrue(visible("eq", "abc", "abc"))
        assertFalse(visible("eq", "ABC", "abc"))
        assertFalse(visible("eq", " 1", "1"))
        assertFalse(visible("eq", "1", " 1"))
        assertTrue(visible("ne", "abc", "abd"))
    }

    @Test fun visibilityOrderingRequiresFiniteDecimals() {
        assertTrue(visible("lt", "20", "19.9"))
        assertFalse(visible("lt", "20", "20"))
        assertTrue(visible("le", "20", "20"))
        assertFalse(visible("le", "20", "20.1"))
        assertTrue(visible("gt", "20", "20.1"))
        assertFalse(visible("gt", "20", "20"))
        assertTrue(visible("ge", "20", "20"))
        assertFalse(visible("ge", "20", "19.9"))
        // Non-decimal actual or rule value always yields false, including overflow and hex.
        assertFalse(visible("lt", "20", "abc"))
        assertFalse(visible("lt", "abc", "1"))
        assertFalse(visible("gt", "1e400", "1"))
        assertFalse(visible("lt", "20", "1e400"))
        assertFalse(visible("lt", "20", "0x10"))
        assertFalse(visible("eq", "16", "0x10"))
        assertFalse(visible("eq", "1e400", "1e999"))
        // Trailing newline is not decimal whitespace: both sides treat it as a raw string.
        assertFalse(visible("lt", "20", "20\n"))
        assertFalse(visible("eq", "20", "20\n"))
        assertTrue(visible("eq", "20\n", "20\n"))
        // 1e400 is not a number, so eq falls back to raw string comparison.
        assertTrue(visible("eq", "1e400", "1e400"))
    }

    @Test fun visibilityEmptyUsesAsciiWhitespaceOnly() {
        assertTrue(visible("empty", "", null))
        assertTrue(visible("empty", "", ""))
        assertTrue(visible("empty", "", "   "))
        assertTrue(visible("empty", "", " \t\n\r\u000B\u000C "))
        assertFalse(visible("empty", "", " x "))
        assertTrue(visible("notEmpty", "", " x "))
        assertFalse(visible("notEmpty", "", ""))
        assertFalse(visible("notEmpty", "", null))
        // NBSP is not ASCII whitespace on either side.
        assertFalse(visible("empty", "", "\u00a0"))
        assertTrue(visible("notEmpty", "", "\u00a0"))
    }

    @Test fun visibilityMissingValueRules() {
        assertTrue(visible("eq", "", null))
        assertFalse(visible("eq", "0", null))
        assertFalse(visible("ne", "", null))
        assertTrue(visible("ne", "0", null))
        assertFalse(visible("lt", "20", null))
        assertFalse(visible("le", "20", null))
        assertFalse(visible("gt", "20", null))
        assertFalse(visible("ge", "20", null))
        assertTrue(visible("empty", "", null))
        assertFalse(visible("notEmpty", "", null))
    }

    @Test fun visibilityUnknownOpDefaultsVisible() {
        assertTrue(visible("contains", "x", "x"))
    }

    @Test fun pruneHiddenDropsSubtreesAndKeepsVisibleContainers() {
        val hide = VisibilityRule("s", "flag", "eq", "on")
        val root = WidgetNode(
            NodeType.COLUMN,
            children = listOf(
                WidgetNode(
                    NodeType.COLUMN,
                    visibleIf = hide,
                    children = listOf(WidgetNode(NodeType.TEXT, text = "ghost")),
                ),
                WidgetNode(
                    NodeType.COLUMN,
                    children = listOf(
                        WidgetNode(NodeType.TEXT, text = "hidden", visibleIf = hide),
                        WidgetNode(NodeType.TEXT, text = "shown"),
                    ),
                ),
                WidgetNode(NodeType.TEXT, text = "hiddenLeaf", visibleIf = hide),
            ),
        )
        val data = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("flag" to "off")))
        val pruned = WidgetNodeRules.pruneHidden(root, data)
        assertEquals(1, pruned.children.size)
        val container = pruned.children[0]
        assertEquals(NodeType.COLUMN, container.type)
        assertEquals(listOf("shown"), container.children.map { it.text })
        // The visible container itself is preserved.
        assertEquals(NodeType.COLUMN, container.type)
    }
}
