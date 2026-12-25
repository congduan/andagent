package com.dc.andagent.widget

import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import com.dc.andagent.R
import com.dc.andagent.widget.model.DataSnapshot
import com.dc.andagent.widget.model.NodeType
import com.dc.andagent.widget.model.SpecCodec
import com.dc.andagent.widget.model.WidgetNodeRules
import com.dc.andagent.widget.render.WidgetRenderer
import com.dc.andagent.widget.render.WidgetSizing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetRendererV3Test {
    private val context = RuntimeEnvironment.getApplication()

    companion object {
        /** 4x4 opaque #FF0000 PNG (73 bytes), decoded by the real BitmapFactory in NATIVE graphics mode. */
        private const val RED_4X4_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAEElEQVR4nGP4z8AARwzEcQCukw/x0F8jngAAAABJRU5ErkJggg=="
    }

    private fun column(children: String, data: String? = null): String {
        val dataPart = if (data == null) "" else ""","data":$data"""
        return """{"schemaVersion":3,"name":"Render","root":{"type":"COLUMN","children":[$children]}$dataPart}"""
    }

    private fun render(code: String): View {
        val spec = SpecCodec.decode(code)
        val views = WidgetRenderer.render(context, spec, null, 0, 320f, 200f, preview = true)
        return views.apply(context, FrameLayout(context))
    }

    private fun <T : View> findNodeOrNull(view: View, cls: Class<T>): T? {
        if (cls.isInstance(view) && view.id == R.id.node) return cls.cast(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findNodeOrNull(view.getChildAt(i), cls)?.let { return it }
            }
        }
        return null
    }

    private fun <T : View> findNode(view: View, cls: Class<T>): T =
        findNodeOrNull(view, cls) ?: throw IllegalStateException("node not found: ${cls.simpleName}")

    @Test fun gaugeDataRendersValueFromStaticSource() {
        val view = render(column(
            """{"type":"GAUGE","binding":"DATA","source":"s","field":"percent"}""",
            """{"sources":{"s":{"type":"STATIC","value":{"percent":"37"},"sample":{"percent":"37"}}}}""",
        ))
        val node = findNode(view, ImageView::class.java)
        assertTrue(node.drawable is BitmapDrawable)
        assertEquals("37%", node.contentDescription)
    }

    @Test fun gaugeLiteralRendersValue() {
        val view = render(column("""{"type":"GAUGE","binding":"LITERAL","value":50}"""))
        val node = findNode(view, ImageView::class.java)
        assertTrue(node.drawable is BitmapDrawable)
        assertEquals("50%", node.contentDescription)
    }

    @Test fun chartRendersSeriesAndLastValue() {
        val view = render(column(
            """{"type":"CHART","binding":"DATA","source":"s","field":"series"}""",
            """{"sources":{"s":{"type":"STATIC","value":{"series":"1,2,3,9"},"sample":{"series":"1,2,3,9"}}}}""",
        ))
        val node = findNode(view, ImageView::class.java)
        assertTrue(node.drawable is BitmapDrawable)
        assertTrue((node.drawable as BitmapDrawable).bitmap.width > 0)
        assertEquals("9", node.contentDescription)
    }

    @Test fun chartEmptySeriesShowsNoData() {
        val view = render(column(
            """{"type":"CHART","binding":"DATA","source":"s","field":"series"}""",
            """{"sources":{"s":{"type":"STATIC","value":{"series":""}}}}""",
        ))
        val node = findNode(view, ImageView::class.java)
        assertTrue(node.drawable is BitmapDrawable)
        assertEquals("暂无数据", node.contentDescription)
    }

    @Test fun imageLiteralContentUriDecodesTwoPassBitmap() {
        // ContentResolver supplier returns a fresh stream on every open, proving the two-pass decode path.
        val uri = Uri.parse("content://com.dc.andagent.test/images/red")
        val png = Base64.decode(RED_4X4_PNG_BASE64, Base64.DEFAULT)
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(png) }
        val code = column("""{"type":"IMAGE","binding":"LITERAL","image":"$uri","text":"Logo","height":16}""")
        val view = render(code)
        val node = findNode(view, ImageView::class.java)
        assertEquals(View.VISIBLE, node.visibility)
        val drawable = node.drawable
        assertTrue(drawable is BitmapDrawable)
        val bitmap = (drawable as BitmapDrawable).bitmap
        val density = context.resources.displayMetrics.density
        // WidgetSizing.fit caps spec padding at 12dp, so inner width is 320 - 12*2; height 16dp, uncondensed.
        assertEquals(((320 - 24) * density).toInt().coerceAtLeast(1), bitmap.width)
        assertEquals((16 * density).toInt().coerceAtLeast(1), bitmap.height)
        assertEquals(0xFFFF0000.toInt(), bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
        assertEquals("Logo", node.contentDescription)
    }

    @Test fun gaugeDataNonFiniteFallsBackToValue() {
        val samples = listOf("NaN", "Infinity", "-Infinity", "1e999")
        for (raw in samples) {
            val view = render(column(
                """{"type":"GAUGE","binding":"DATA","source":"s","field":"percent","value":42}""",
                """{"sources":{"s":{"type":"STATIC","value":{"percent":"$raw"},"sample":{"percent":"$raw"}}}}""",
            ))
            val node = findNode(view, ImageView::class.java)
            assertEquals("sample $raw", "42%", node.contentDescription)
        }
    }

    @Test fun imageDataWithIllegalRuntimeUriIsGone() {
        val view = render(column(
            """{"type":"IMAGE","binding":"DATA","source":"s","field":"img"}""",
            """{"sources":{"s":{"type":"STATIC","value":{"img":"file:///etc/passwd"},"sample":{"img":"file:///etc/passwd"}}}}""",
        ))
        val node = findNode(view, ImageView::class.java)
        assertEquals(View.GONE, node.visibility)
    }

    @Test fun progressRenderingDoesNotRegress() {
        val view = render(column("""{"type":"PROGRESS","binding":"LITERAL","value":50}"""))
        val node = findNode(view, ProgressBar::class.java)
        assertNotNull(node)
        assertEquals(50, node.progress)
    }

    @Test fun sizingScalesExplicitHeightsOnTinyCard() {
        val code = column(
            """{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1","height":64},""" +
                """{"type":"GAUGE","binding":"LITERAL","value":50,"height":64},""" +
                """{"type":"CHART","binding":"DATA","source":"s","field":"x","height":64}""",
            """{"sources":{"s":{"type":"STATIC","value":{"x":"1,2,3"}}}}""",
        )
        val spec = SpecCodec.decode(code)
        val data = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("x" to "1,2,3")))
        val tiny = WidgetSizing.fit(context, spec, 320f, 120f, data)
        assertTrue(tiny.condensed)
        assertTrue(tiny.spec.root.children.all { it.height == 0 || it.height >= 1 })
        assertTrue(tiny.spec.root.children.any { it.height > 0 })
        val normal = WidgetSizing.fit(context, spec, 320f, 300f, data)
        assertFalse(normal.condensed)
    }

    @Test fun imageDecodeReadsProviderOnceIntoSingleSnapshot() {
        // A second open would see the empty stream; the single-snapshot decode must not need it.
        val uri = Uri.parse("content://com.dc.andagent.test/images/flaky")
        val png = Base64.decode(RED_4X4_PNG_BASE64, Base64.DEFAULT)
        var opened = 0
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            opened++
            if (opened == 1) ByteArrayInputStream(png) else ByteArrayInputStream(ByteArray(0))
        }
        val view = render(column("""{"type":"IMAGE","binding":"LITERAL","image":"$uri","height":16}"""))
        val node = findNode(view, ImageView::class.java)
        assertEquals(1, opened)
        assertEquals(View.VISIBLE, node.visibility)
        assertTrue(node.drawable is BitmapDrawable)
    }

    @Test fun imageOversizedStreamIsGone() {
        val uri = Uri.parse("content://com.dc.andagent.test/images/huge")
        val oversized = ByteArray(4 * 1024 * 1024 + 1)
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(oversized) }
        val view = render(column("""{"type":"IMAGE","binding":"LITERAL","image":"$uri","height":16}"""))
        assertEquals(View.GONE, findNode(view, ImageView::class.java).visibility)
    }

    @Test fun sizingScalesDefaultHeightsInsteadOfFallingBackToText() {
        val code = column(
            """{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1"},""" +
                """{"type":"GAUGE","binding":"LITERAL","value":50},""" +
                """{"type":"CHART","binding":"DATA","source":"s","field":"x"}""",
            """{"sources":{"s":{"type":"STATIC","value":{"x":"1,2,3"}}}}""",
        )
        val spec = SpecCodec.decode(code)
        val data = DataSnapshot(LocalDate.now(), 50, mapOf("s" to mapOf("x" to "1,2,3")))
        val tiny = WidgetSizing.fit(context, spec, 320f, 120f, data)
        assertTrue(tiny.condensed)
        assertEquals(
            listOf(NodeType.IMAGE, NodeType.GAUGE, NodeType.CHART),
            tiny.spec.root.children.map { it.type },
        )
        assertTrue(
            tiny.spec.root.children.all {
                it.height in 1 until WidgetNodeRules.effectiveHeight(it.type, 0)
            },
        )
    }
}
