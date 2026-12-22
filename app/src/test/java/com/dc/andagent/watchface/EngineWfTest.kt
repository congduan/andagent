package com.dc.andagent.watchface

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineWfTest {

    @Test
    fun parsesAndValidatesRealJsFace() {
        val bytes = javaClass.classLoader!!.getResourceAsStream("watchface/aurora.bin")!!.readBytes()
        val info = EngineWf.validate(bytes)
        assertTrue("crc must be valid", info.crcValid)
        assertEquals(1, info.blocks)
        assertEquals("Aurora", info.name)
        assertEquals(32, info.uniqueId.length)
        assertEquals("com.heytap.wearable.enginewf.CUSTOM_" + info.uniqueId.substring(0, 10).uppercase(), info.packageName)
        assertEquals(info.packageName + ".bin", info.wireFileName)
        assertTrue(info.hasScript)
        assertTrue(info.ok)

        // byte-exact container round trip
        val repacked = EngineWf.pack(EngineWf.parse(bytes))
        assertTrue(repacked.contentEquals(bytes))

        // PNG atlas round trip
        val atlas = EngineWf.find(EngineWf.parse(bytes), "bin/res/drawable/pic.bin")
        assertNotNull(atlas)
        val pngs = EngineWf.parseAtlas(atlas!!)
        assertTrue(pngs.size > 100)
        assertTrue(EngineWf.packAtlas(pngs).contentEquals(atlas))

        // preview extraction
        val preview = EngineWf.previewPng(bytes)
        assertNotNull(preview)
        assertTrue(preview!!.size > 1000)
        assertTrue(preview[0] == 0x89.toByte() && preview[1] == 'P'.code.toByte())
    }

    @Test
    fun tamperedPayloadFailsCrc() {
        val bytes = javaClass.classLoader!!.getResourceAsStream("watchface/aurora.bin")!!.readBytes()
        val copy = bytes.copyOf()
        copy[copy.size / 2] = (copy[copy.size / 2].toInt() xor 0xFF).toByte()
        val info = EngineWf.validate(copy)
        assertFalse(info.crcValid)
        assertFalse(info.ok)
    }

    @Test
    fun buildsSmallConsistentPackage() {
        val uuid = "0123456789abcdef0123456789abcdef"
        val entries = listOf(
            EngineWf.Entry("bin/setting.bin", EngineWf.makeSetting(uuid)),
            EngineWf.Entry("bin/aod/setting.bin", EngineWf.makeSetting(uuid)),
            EngineWf.Entry("bin/font_cn0.bin", EngineWf.makeFontDescriptor("Demo", 0, 2)),
            EngineWf.Entry("bin/script/main.js", "// x".toByteArray()),
            EngineWf.Entry("bin/res/drawable/pic.bin", EngineWf.packAtlas(listOf(tinyPng(), tinyPng(2, 3)))),
        )
        val data = EngineWf.packBlock(entries)
        val info = EngineWf.validate(data)
        assertTrue(info.ok)
        assertEquals("Demo", info.name)
        assertEquals("com.heytap.wearable.enginewf.CUSTOM_0123456789", info.packageName)

        val blocks = EngineWf.parse(data)
        val atlas = EngineWf.find(blocks, "bin/res/drawable/pic.bin")!!
        val pngs = EngineWf.parseAtlas(atlas)
        assertEquals(2, pngs.size)
        assertTrue(EngineWf.packAtlas(pngs).contentEquals(atlas))
    }

    @Test
    fun md5PackageRuleIsAcceptedWithFileNameHint() {
        val suffix = "14D8D2A9F1"
        val pkg = EngineWf.packageForSuffix(suffix)
        val uid = EngineWf.uuidForSuffix(suffix)
        assertEquals(32, uid.length)
        val data = EngineWf.packBlock(listOf(
            EngineWf.Entry("bin/setting.bin", EngineWf.makeSetting(uid)),
            EngineWf.Entry("bin/font_cn0.bin", EngineWf.makeFontDescriptor("Md5Rule", 0, 2)),
            EngineWf.Entry("bin/script/main.js", "// x".toByteArray()),
        ))
        val hinted = EngineWf.validate(data, pkg + ".bin")
        assertTrue(hinted.ok)
        assertEquals(pkg, hinted.packageName)
        assertEquals(pkg + ".bin", hinted.wireFileName)
    }

    /** 1x1 (or n x m) valid PNG built by hand. */
    private fun tinyPng(w: Int = 1, h: Int = 1): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        fun be(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        val ihdrData = be(w) + be(h) + byteArrayOf(8, 6, 0, 0, 0)
        val ihdrType = "IHDR".toByteArray()
        val ihdr = be(ihdrData.size) + ihdrType + ihdrData + be(crc(ihdrType + ihdrData))
        val raw = ByteArray(h * (1 + w * 4)) // filter 0 + RGBA zero
        val idatData = java.io.ByteArrayOutputStream().apply {
            val def = java.util.zip.DeflaterOutputStream(this)
            def.write(raw); def.finish()
        }.toByteArray()
        val idatType = "IDAT".toByteArray()
        val idat = be(idatData.size) + idatType + idatData + be(crc(idatType + idatData))
        val iendType = "IEND".toByteArray()
        val iend = be(0) + iendType + be(crc(iendType))
        return sig + ihdr + idat + iend
    }

    /** CRC-32 (PNG chunk CRC). */
    private fun crc(b: ByteArray): Int {
        val c = java.util.zip.CRC32()
        c.update(b)
        return c.value.toInt()
    }
}
