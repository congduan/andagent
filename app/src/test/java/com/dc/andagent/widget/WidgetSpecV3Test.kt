package com.dc.andagent.widget

import com.dc.andagent.widget.model.SpecCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WidgetSpecV3Test {
    private fun spec(version: Int = 3, root: String, data: String? = null): String {
        val dataPart = if (data == null) "" else ""","data":$data"""
        return """{"schemaVersion":$version,"name":"Test","root":$root$dataPart}"""
    }

    private fun column(child: String, data: String? = null): String =
        spec(root = """{"type":"COLUMN","children":[$child]}""", data = data)

    private val staticData = """{"sources":{"s":{"type":"STATIC","value":{"x":"1"}}}}"""

    private fun roundTrip(raw: String) {
        val decoded = SpecCodec.decode(raw)
        assertEquals(3, decoded.schemaVersion)
        val again = SpecCodec.decode(SpecCodec.encode(decoded))
        assertEquals(decoded, again)
    }

    private fun reject(raw: String) {
        assertThrows(IllegalArgumentException::class.java) { SpecCodec.decode(raw) }
    }

    @Test fun decodesV1AndMigratesToV3() {
        val decoded = SpecCodec.decode(spec(version = 1, root = """{"type":"COLUMN","children":[{"type":"TEXT","text":"hi"}]}"""))
        assertEquals(3, decoded.schemaVersion)
        assertNull(decoded.root.children[0].image)
        assertEquals(0, decoded.root.children[0].height)
    }

    @Test fun decodesV2AndMigratesToV3() {
        val decoded = SpecCodec.decode(spec(version = 2, root = """{"type":"COLUMN","children":[{"type":"PROGRESS","value":30}]}"""))
        assertEquals(3, decoded.schemaVersion)
        assertEquals(30, decoded.root.children[0].value)
        assertNull(decoded.root.children[0].image)
        assertEquals(0, decoded.root.children[0].height)
    }

    @Test fun imageLiteralContentRoundTrips() {
        roundTrip(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1","height":40,"text":"pic"}"""))
    }

    @Test fun imageDataRoundTrips() {
        roundTrip(column("""{"type":"IMAGE","binding":"DATA","source":"s","field":"x"}""", staticData))
    }

    @Test fun gaugeLiteralRoundTrips() {
        roundTrip(column("""{"type":"GAUGE","binding":"LITERAL","value":37,"height":48}"""))
    }

    @Test fun gaugeBatteryRoundTrips() {
        roundTrip(column("""{"type":"GAUGE","binding":"BATTERY","color":"#FF8800"}"""))
    }

    @Test fun gaugeDataRoundTrips() {
        roundTrip(column("""{"type":"GAUGE","binding":"DATA","source":"s","field":"x"}""", staticData))
    }

    @Test fun chartDataRoundTrips() {
        roundTrip(column("""{"type":"CHART","binding":"DATA","source":"s","field":"x","height":32}""", staticData))
    }

    @Test fun rejectsUnsupportedVersion() {
        reject(spec(version = 4, root = """{"type":"COLUMN"}"""))
    }

    @Test fun rejectsImageLiteralWithoutImage() {
        reject(column("""{"type":"IMAGE","binding":"LITERAL"}"""))
    }

    @Test fun rejectsImageLiteralHttps() {
        reject(column("""{"type":"IMAGE","binding":"LITERAL","image":"https://example.com/a.png"}"""))
    }

    @Test fun rejectsTextWithImage() {
        reject(column("""{"type":"TEXT","text":"hi","image":"content://com.example/a/1"}"""))
    }

    @Test fun rejectsImageWithCountdown() {
        reject(column("""{"type":"IMAGE","binding":"COUNTDOWN","targetDate":"2030-01-01","image":"content://com.example/a/1"}"""))
    }

    @Test fun rejectsGaugeWithDateOrCountdown() {
        reject(column("""{"type":"GAUGE","binding":"DATE"}"""))
        reject(column("""{"type":"GAUGE","binding":"COUNTDOWN","targetDate":"2030-01-01"}"""))
    }

    @Test fun rejectsChartLiteral() {
        reject(column("""{"type":"CHART","binding":"LITERAL"}"""))
    }

    @Test fun rejectsChartDataMissingField() {
        reject(column("""{"type":"CHART","binding":"DATA","source":"s"}""", staticData))
    }

    @Test fun rejectsTextHeight() {
        reject(column("""{"type":"TEXT","text":"hi","height":10}"""))
    }

    @Test fun rejectsGaugeHeightOutOfRange() {
        reject(column("""{"type":"GAUGE","binding":"LITERAL","height":8}"""))
        reject(column("""{"type":"GAUGE","binding":"LITERAL","height":65}"""))
    }

    @Test fun rejectsImageHeightOutOfRange() {
        reject(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1","height":15}"""))
        reject(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1","height":121}"""))
    }

    @Test fun rejectsChartHeightOutOfRange() {
        reject(column("""{"type":"CHART","binding":"DATA","source":"s","field":"x","height":15}""", staticData))
        reject(column("""{"type":"CHART","binding":"DATA","source":"s","field":"x","height":65}""", staticData))
    }

    @Test fun rejectsImageTooLongOrWithWhitespace() {
        reject(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://${"a".repeat(2040)}"}"""))
        reject(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://a b"}"""))
    }

    @Test fun rejectsImageDataDeclaringImage() {
        reject(column("""{"type":"IMAGE","binding":"DATA","source":"s","field":"x","image":"content://com.example/a/1"}""", staticData))
    }

    @Test fun rejectsChartWithChildren() {
        reject(column("""{"type":"CHART","binding":"DATA","source":"s","field":"x","children":[{"type":"TEXT","text":"a"}]}""", staticData))
    }

    @Test fun enforcesFortyNodeLimit() {
        val children = (1..40).joinToString(",") { """{"type":"TEXT","text":"$it"}""" }
        reject(spec(root = """{"type":"COLUMN","children":[$children]}"""))
    }

    @Test fun acceptsBoundaryHeights() {
        SpecCodec.decode(column("""{"type":"GAUGE","binding":"LITERAL","height":24}"""))
        SpecCodec.decode(column("""{"type":"GAUGE","binding":"LITERAL","height":64}"""))
        SpecCodec.decode(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1","height":16}"""))
        SpecCodec.decode(column("""{"type":"IMAGE","binding":"LITERAL","image":"content://com.example/a/1","height":120}"""))
        SpecCodec.decode(column("""{"type":"CHART","binding":"DATA","source":"s","field":"x","height":16}""", staticData))
        SpecCodec.decode(column("""{"type":"CHART","binding":"DATA","source":"s","field":"x","height":64}""", staticData))
    }

    @Test fun rejectsNonIntegerJsonHeight() {
        reject(column("""{"type":"GAUGE","binding":"LITERAL","height":"40"}"""))
        reject(column("""{"type":"GAUGE","binding":"LITERAL","height":null}"""))
        reject(column("""{"type":"GAUGE","binding":"LITERAL","height":24.5}"""))
    }

    @Test fun rejectsNonStringJsonImage() {
        reject(column("""{"type":"IMAGE","binding":"LITERAL","image":123}"""))
    }

    @Test fun decodesWebCanonicalV3Json() {
        // Same field names as WidgetPreviewCard.canonicalJson: schemaVersion, image, height, uppercase node types.
        val raw = """{"schemaVersion":3,"name":"Canon","background":"#17212C","padding":16,"root":{"type":"COLUMN","text":"","textSize":18,"maxLines":3,"color":"#FFFFFF","padding":0,"size":8,"value":50,"binding":"LITERAL","children":[{"type":"IMAGE","text":"","textSize":18,"maxLines":3,"color":"#FFFFFF","padding":0,"size":8,"value":50,"binding":"LITERAL","image":"content://com.example/a/1","height":64,"children":[]},{"type":"GAUGE","text":"","textSize":18,"maxLines":3,"color":"#FFFFFF","padding":0,"size":8,"value":50,"binding":"LITERAL","height":48,"children":[]},{"type":"CHART","text":"","textSize":18,"maxLines":3,"color":"#FFFFFF","padding":0,"size":8,"value":50,"binding":"DATA","source":"s","field":"x","height":32,"children":[]}]},"data":{"sources":{"s":{"type":"STATIC","value":{"x":"1,2,3"}}}}}"""
        val decoded = SpecCodec.decode(raw)
        assertEquals(3, decoded.schemaVersion)
        assertEquals("content://com.example/a/1", decoded.root.children[0].image)
        assertEquals(64, decoded.root.children[0].height)
    }

    @Test fun visibleIfRoundTripsOnLeafAndContainerNodes() {
        roundTrip(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"x","op":"lt","value":"20"}}""", staticData))
        roundTrip(column("""{"type":"GAUGE","binding":"LITERAL","visibleIf":{"source":"s","field":"x","op":"notEmpty"}}""", staticData))
        roundTrip(column("""{"type":"COLUMN","visibleIf":{"source":"s","field":"x","op":"eq","value":"1"},"children":[{"type":"TEXT","text":"a"}]}""", staticData))
        roundTrip(column("""{"type":"ROW","children":[{"type":"SPACER","visibleIf":{"source":"s","field":"x","op":"empty"}},{"type":"PROGRESS","visibleIf":{"source":"s","field":"x","op":"ge","value":"0"}}]}""", staticData))
    }

    @Test fun rejectsRootVisibleIf() {
        reject(spec(
            root = """{"type":"COLUMN","visibleIf":{"source":"s","field":"x","op":"eq","value":"1"},"children":[]}""",
            data = staticData,
        ))
    }

    @Test fun rejectsVisibleIfUndefinedSource() {
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"nope","field":"x","op":"eq","value":"1"}}""", staticData))
    }

    @Test fun rejectsVisibleIfInvalidOp() {
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"x","op":"contains","value":"1"}}""", staticData))
    }

    @Test fun rejectsVisibleIfNonStringFields() {
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"x","op":"eq","value":123}}""", staticData))
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"x","op":1}}""", staticData))
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":1,"field":"x"}}""", staticData))
    }

    @Test fun rejectsVisibleIfNonObject() {
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":[]}""", staticData))
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":"x"}""", staticData))
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":null}""", staticData))
    }

    @Test fun rejectsVisibleIfInvalidSourceOrFieldFormat() {
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"Bad-Key","field":"x"}}""", staticData))
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"1bad"}}""", staticData))
    }

    @Test fun rejectsVisibleIfValueTooLong() {
        reject(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"x","value":"${"a".repeat(401)}"}}""", staticData))
        SpecCodec.decode(column("""{"type":"TEXT","text":"hi","visibleIf":{"source":"s","field":"x","value":"${"a".repeat(400)}"}}""", staticData))
    }
}
