package com.dc.andagent.widget

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.dc.andagent.R
import com.dc.andagent.widget.model.DataSnapshot
import com.dc.andagent.widget.model.NodeType
import com.dc.andagent.widget.model.SpecCodec
import com.dc.andagent.widget.model.WidgetNodeRules
import com.dc.andagent.widget.render.WidgetRenderer
import com.dc.andagent.widget.render.WidgetSizing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetVisibilityTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun column(children: String, data: String? = null): String {
        val dataPart = if (data == null) "" else ""","data":$data"""
        return """{"schemaVersion":3,"name":"Visible","root":{"type":"COLUMN","children":[$children]}$dataPart}"""
    }

    private fun staticData(vararg fields: Pair<String, String>): String =
        """{"sources":{"s":{"type":"STATIC","value":{${fields.joinToString(",") { "\"${it.first}\":\"${it.second}\"" }}},"sample":{${fields.joinToString(",") { "\"${it.first}\":\"${it.second}\"" }}}}}}"""

    private fun render(code: String, height: Float = 200f): View {
        val spec = SpecCodec.decode(code)
        val views = WidgetRenderer.render(context, spec, null, 0, 320f, height, preview = true)
        return views.apply(context, FrameLayout(context))
    }

    private fun texts(view: View): List<String> {
        val out = mutableListOf<String>()
        fun visit(v: View) {
            if (v is TextView && v.id == R.id.node) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) visit(v.getChildAt(i))
        }
        visit(view)
        return out
    }

    private fun nodeGroups(view: View): List<ViewGroup> {
        val out = mutableListOf<ViewGroup>()
        fun visit(v: View) {
            if (v is ViewGroup && v.id == R.id.node) out += v
            if (v is ViewGroup) for (i in 0 until v.childCount) visit(v.getChildAt(i))
        }
        visit(view)
        return out
    }

    @Test fun visibleIfShowsAndHidesNodesInRealRender() {
        val code = column(
            """{"type":"TEXT","text":"shown-low","visibleIf":{"source":"s","field":"percent","op":"gt","value":"20"}},""" +
                """{"type":"TEXT","text":"hidden-high","visibleIf":{"source":"s","field":"percent","op":"gt","value":"30"}},""" +
                """{"type":"TEXT","text":"plain"}""",
            staticData("percent" to "25"),
        )
        val rendered = texts(render(code))
        assertTrue(rendered.contains("shown-low"))
        assertTrue(rendered.contains("plain"))
        assertFalse(rendered.contains("hidden-high"))
    }

    @Test fun hidingGaugeAndChartShrinksMeasuredHeightWithoutCondensing() {
        val code = column(
            """{"type":"TEXT","text":"battery"},""" +
                """{"type":"GAUGE","binding":"LITERAL","value":50,"visibleIf":{"source":"s","field":"show","op":"eq","value":"yes"}},""" +
                """{"type":"CHART","binding":"DATA","source":"s","field":"x","visibleIf":{"source":"s","field":"show","op":"eq","value":"yes"}}""",
            staticData("show" to "no", "x" to "1,2,3"),
        )
        val spec = SpecCodec.decode(code)
        val data = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("show" to "no", "x" to "1,2,3")))
        fun minUncondensedHeight(input: com.dc.andagent.widget.model.WidgetSpec): Int {
            for (h in 40..400) {
                if (!WidgetSizing.fit(context, input, 320f, h.toFloat(), data).condensed) return h
            }
            throw AssertionError("never uncondensed")
        }
        val hiddenMin = minUncondensedHeight(spec)
        val shownSpec = spec.copy(
            root = spec.root.copy(children = spec.root.children.map {
                if (it.type == NodeType.GAUGE || it.type == NodeType.CHART) it.copy(visibleIf = null) else it
            }),
        )
        val shownMin = minUncondensedHeight(shownSpec)
        assertTrue("hidden nodes should need less height: hidden=$hiddenMin shown=$shownMin", shownMin > hiddenMin)
        // Just below the all-visible threshold the card condenses, but the pruned tree still fits uncondensed.
        assertTrue(WidgetSizing.fit(context, shownSpec, 320f, (shownMin - 1).toFloat(), data).condensed)
        val hiddenFit = WidgetSizing.fit(context, spec, 320f, (shownMin - 1).toFloat(), data)
        assertFalse(hiddenFit.condensed)
        assertEquals(listOf(NodeType.TEXT), hiddenFit.spec.root.children.map { it.type })
    }

    @Test fun rowReallocatesVisibleChildrenWhenOneIsHidden() {
        val sources = """{"sources":{"s":{"type":"STATIC","value":{"flag":"1"},"sample":{"flag":"1"}}}}"""
        val hiddenCode = """{"schemaVersion":3,"name":"Row","root":{"type":"COLUMN","children":[{"type":"ROW","children":[{"type":"TEXT","text":"a","visibleIf":{"source":"s","field":"flag","op":"eq","value":"1"}},{"type":"TEXT","text":"b","visibleIf":{"source":"s","field":"flag","op":"eq","value":"2"}}]}]},"data":$sources}"""
        val hiddenView = render(hiddenCode)
        assertEquals(listOf("a"), texts(hiddenView))
        val row = nodeGroups(hiddenView).first { g ->
            g.childCount == 1 && g.getChildAt(0).let { it is TextView && it.id == R.id.node }
        }
        assertEquals(1, row.childCount)

        val bothCode = """{"schemaVersion":3,"name":"Row","root":{"type":"COLUMN","children":[{"type":"ROW","children":[{"type":"TEXT","text":"a","visibleIf":{"source":"s","field":"flag","op":"eq","value":"1"}},{"type":"TEXT","text":"b","visibleIf":{"source":"s","field":"flag","op":"notEmpty"}}]}]},"data":$sources}"""
        val bothView = render(bothCode)
        assertEquals(listOf("a", "b"), texts(bothView))
        val bothRow = nodeGroups(bothView).first { g ->
            g.childCount == 2 && (0 until g.childCount).all { g.getChildAt(it).let { c -> c is TextView && c.id == R.id.node } }
        }
        assertEquals(2, bothRow.childCount)
        // The surviving child reclaims the width the hidden sibling used to occupy.
        val hiddenWidth = (0 until row.childCount).maxOf { row.getChildAt(it).layoutParams.width }
        val bothWidth = bothRow.getChildAt(0).layoutParams.width
        assertTrue("hidden=$hiddenWidth both=$bothWidth", hiddenWidth > bothWidth)
    }

    @Test fun hiddenContainerRemovesWholeSubtree() {
        val code = column(
            """{"type":"COLUMN","visibleIf":{"source":"s","field":"flag","op":"eq","value":"2"},"children":[{"type":"TEXT","text":"group-hidden"}]},""" +
                """{"type":"TEXT","text":"group-visible","visibleIf":{"source":"s","field":"flag","op":"eq","value":"1"}}""",
            staticData("flag" to "1"),
        )
        val rendered = texts(render(code))
        assertEquals(listOf("group-visible"), rendered)
    }

    @Test fun tinyCardFallbackDoesNotResurrectHiddenNodes() {
        val longText = "visible-" + "x".repeat(390)
        val code = column(
            """{"type":"TEXT","binding":"BATTERY","text":"Battery: ","visibleIf":{"source":"s","field":"flag","op":"eq","value":"no"}},""" +
                """{"type":"TEXT","text":"hidden-title","textSize":24,"visibleIf":{"source":"s","field":"flag","op":"eq","value":"no"}},""" +
                """{"type":"TEXT","text":"$longText","maxLines":6}""",
            staticData("flag" to "yes"),
        )
        val spec = SpecCodec.decode(code)
        val data = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("flag" to "yes")))
        // 60dp is too short for the uncondensed layout, so WidgetSizing.fit takes the flatten() fallback.
        val fitted = WidgetSizing.fit(context, spec, 320f, 60f, data)
        assertTrue(fitted.condensed)
        // Fallback tree keeps exactly the surviving primary text, single-line and shrunk.
        assertEquals(1, fitted.spec.root.children.size)
        val survivor = fitted.spec.root.children.single()
        assertEquals(longText, survivor.text)
        assertEquals(1, survivor.maxLines)
        assertTrue(survivor.textSize <= 24)
        val rendered = texts(render(code, 60f))
        assertTrue(rendered.contains(longText))
        assertFalse(rendered.any { it.contains("电量未知") || it.contains("Battery") || it.contains("hidden-title") })
    }

    @Test fun rowExcludesHiddenSpacerFromFixedWidth() {
        val sources = """{"sources":{"s":{"type":"STATIC","value":{"show":"no"},"sample":{"show":"no"}}}}"""
        val code = """{"schemaVersion":3,"name":"Row","root":{"type":"COLUMN","children":[{"type":"ROW","children":[""" +
            """{"type":"TEXT","text":"a"},""" +
            """{"type":"SPACER","size":24,"visibleIf":{"source":"s","field":"show","op":"eq","value":"yes"}},""" +
            """{"type":"TEXT","text":"b"}]}]},"data":$sources}"""
        val spec = SpecCodec.decode(code)
        val data = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("show" to "no")))
        val prunedRow = WidgetNodeRules.pruneHidden(spec.root, data).children.single()
        assertEquals(listOf("a", "b"), texts(render(code)))
        val row = nodeGroups(render(code)).first { it is LinearLayout && it.orientation == LinearLayout.HORIZONTAL }
        // Hidden SPACER is gone, so the remaining visible children count matches pruneHidden.
        assertEquals(prunedRow.children.size, row.childCount)
        assertEquals(prunedRow.children.size, prunedRow.children.count { it.type != NodeType.SPACER })
        val widths = (0 until row.childCount).map { row.getChildAt(it).layoutParams.width }
        assertTrue(widths.all { it > 0 })
        assertEquals(1, widths.distinct().size)
    }
}
