package com.dc.andagent.watchface

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Container toolkit for OPPO Watch S / Glyphix OS "enginewf" watch-face packages (.bin).
 *
 * Layout (verified byte-exact against shipped watch faces):
 *   block header 32B: b"oppo" | version (BE u32, 1) | R (LE u32, bytes after header) |
 *                     N (LE u32 entries) | crc16 (LE u16 over block[32..32+R]) | zero pad
 *   directory N x 74B: name[64] | offset (LE u32, from block start) | length (LE u32) | crc16 (LE u16)
 *   payloads, first offset = 32 + N*74
 *
 * A JS watch face is a single block holding setting.bin (OPPO_WF + 32-hex UUID), fonts,
 * bin/res/drawable/pic.bin (PNG atlas), bin/script/{main.js,js_asset.js}, AOD twins and previews.
 */
object EngineWf {
    private const val HDR = 32
    private const val DIR = 74

    private val crcTable: IntArray = IntArray(256) { i ->
        var crc = i shl 8
        repeat(8) {
            crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            crc = crc and 0xFFFF
        }
        crc
    }

    fun crc16(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in from until to) {
            crc = ((crc shl 8) xor crcTable[((crc ushr 8) xor (data[i].toInt() and 0xFF)) and 0xFF]) and 0xFFFF
        }
        return crc
    }

    data class Entry(val name: String, val data: ByteArray, val crc: Int = 0)
    data class Block(val version: Int, val entries: List<Entry>, var crcOk: Boolean = true)

    class FormatException(message: String) : Exception(message)

    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun putU16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putU32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
        b[o + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun parse(data: ByteArray): List<Block> {
        val blocks = ArrayList<Block>()
        var i = 0
        while (i + HDR <= data.size) {
            if (data[i] != 'o'.code.toByte() || data[i + 1] != 'p'.code.toByte() ||
                data[i + 2] != 'p'.code.toByte() || data[i + 3] != 'o'.code.toByte()
            ) throw FormatException("no 'oppo' magic at offset $i")
            val version = ((data[i + 4].toInt() and 0xFF) shl 24) or ((data[i + 5].toInt() and 0xFF) shl 16) or
                ((data[i + 6].toInt() and 0xFF) shl 8) or (data[i + 7].toInt() and 0xFF)
            val r = u32(data, i + 8).toLong() and 0xFFFFFFFFL
            val n = u32(data, i + 12).toLong() and 0xFFFFFFFFL
            val stored = u16(data, i + 16)
            val d0 = i + HDR
            val endL = d0.toLong() + r
            if (endL > data.size.toLong()) throw FormatException("block at $i runs past EOF")
            val end = endL.toInt()
            if (n * DIR > r || n > 4096L) throw FormatException("directory does not fit in block")
            var crcOk = crc16(data, d0, end) == stored
            val entries = ArrayList<Entry>(n.toInt())
            var c = d0
            for (k in 0 until n) {
                val nameBytes = data.copyOfRange(c, c + 64)
                var len = 0
                while (len < 64 && nameBytes[len].toInt() != 0) len++
                val name = String(nameBytes, 0, len, Charsets.UTF_8)
                val offL = u32(data, c + 64).toLong() and 0xFFFFFFFFL
                val lnL = u32(data, c + 68).toLong() and 0xFFFFFFFFL
                val ecrc = u16(data, c + 72)
                c += DIR
                val startL = i.toLong() + offL
                if (offL < 0 || startL + lnL > endL) throw FormatException("entry $name out of range")
                val payload = data.copyOfRange(startL.toInt(), (startL + lnL).toInt())
                if (crc16(payload) != ecrc) crcOk = false
                entries.add(Entry(name, payload, ecrc))
            }
            blocks.add(Block(version, entries, crcOk))
            i = end
        }
        if (i != data.size) throw FormatException("trailing ${data.size - i} bytes after last block")
        return blocks
    }

    fun packBlock(entries: List<Entry>, version: Int = 1, sort: Boolean = true): ByteArray {
        val items = if (sort) entries.sortedBy { it.name } else entries
        val n = items.size
        val dirLen = HDR + n * DIR
        val payloadTotal = items.sumOf { it.data.size }
        val bodyLen = n * DIR + payloadTotal
        val out = ByteArray(HDR + bodyLen)
        out[0] = 'o'.code.toByte(); out[1] = 'p'.code.toByte(); out[2] = 'p'.code.toByte(); out[3] = 'o'.code.toByte()
        out[4] = ((version ushr 24) and 0xFF).toByte()
        out[5] = ((version ushr 16) and 0xFF).toByte()
        out[6] = ((version ushr 8) and 0xFF).toByte()
        out[7] = (version and 0xFF).toByte()
        putU32(out, 8, bodyLen)
        putU32(out, 12, n)
        var off = dirLen
        var c = HDR
        for (e in items) {
            val nb = e.name.toByteArray(Charsets.UTF_8)
            val copy = minOf(nb.size, 64)
            System.arraycopy(nb, 0, out, c, copy)
            putU32(out, c + 64, off)
            putU32(out, c + 68, e.data.size)
            putU16(out, c + 72, crc16(e.data))
            c += DIR
            off += e.data.size
        }
        var p = dirLen
        for (e in items) {
            System.arraycopy(e.data, 0, out, p, e.data.size)
            p += e.data.size
        }
        putU16(out, 16, crc16(out, HDR, out.size))
        return out
    }

    fun pack(blocks: List<Block>): ByteArray {
        val out = ByteArrayOutputStream()
        for (b in blocks) out.write(packBlock(b.entries, b.version, sort = false))
        return out.toByteArray()
    }

    fun find(blocks: List<Block>, name: String): ByteArray? {
        for (b in blocks) for (e in b.entries) if (e.name == name) return e.data
        return null
    }

    /** Returns lowercase 32-hex UUID if the blob is an OPPO_WF setting block. */
    fun settingUuid(setting: ByteArray?): String? {
        if (setting == null || setting.size < 48) return null
        if (String(setting, 0, 7, Charsets.US_ASCII) != "OPPO_WF") return null
        val s = String(setting, 16, 32, Charsets.US_ASCII)
        if (!s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
        return s.lowercase(Locale.US)
    }

    fun md5Hex(text: String): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        val d = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (b in d) sb.append(String.format(java.util.Locale.US, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private val SCRIPT_PKG_RE = Regex("^com\\.heytap\\.wearable\\.enginewf\\.CUSTOM_([0-9A-Fa-f]{10})\\.[bB][iI][nN]$")

    /** Package name for a 10-hex suffix; UUID is md5(packageName), per the package format. */
    fun packageForSuffix(suffix10: String): String =
        "com.heytap.wearable.enginewf.CUSTOM_" + suffix10.uppercase(java.util.Locale.US)

    fun uuidForSuffix(suffix10: String): String = md5Hex(packageForSuffix(suffix10))

    fun makeSetting(uuidHex: String): ByteArray {
        require(uuidHex.length == 32) { "uuid must be 32 hex chars" }
        val b = ByteArray(256)
        System.arraycopy("OPPO_WF".toByteArray(Charsets.US_ASCII), 0, b, 0, 7)
        b[12] = 'x'.code.toByte(); b[13] = 'V'.code.toByte(); b[14] = '4'.code.toByte(); b[15] = 0x12
        System.arraycopy(uuidHex.lowercase(Locale.US).toByteArray(Charsets.US_ASCII), 0, b, 16, 32)
        putU32(b, 48, 0x2710)
        b[52] = 1; b[53] = 3; b[54] = 0; b[55] = 1
        putU32(b, 184, 1)
        return b
    }

    fun makeFontDescriptor(name: String, index: Int, kind: Int, fallback: String = " -:0123456789"): ByteArray {
        val nb = name.toByteArray(Charsets.UTF_8)
        val fb = fallback.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        val hdr = ByteArray(40)
        hdr[0] = 'x'.code.toByte(); hdr[1] = 'V'.code.toByte(); hdr[2] = '4'.code.toByte(); hdr[3] = 0x12
        putU32(hdr, 4, index)
        putU32(hdr, 8, kind)
        putU32(hdr, 24, nb.size)
        putU32(hdr, 28, 40)
        if (kind == 2) {
            putU32(hdr, 32, fb.size)
            putU32(hdr, 36, 40 + nb.size)
            out.write(hdr); out.write(nb); out.write(fb)
        } else {
            out.write(hdr); out.write(nb)
        }
        return out.toByteArray()
    }

    fun makePreview(png: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val h = ByteArray(12)
        putU16(h, 0, 288); putU16(h, 2, 280); putU32(h, 4, 0); putU32(h, 8, png.size)
        out.write(h); out.write(png)
        return out.toByteArray()
    }

    /**
     * view_img.bin = header (width=480, height=468, 1, len+4) + RGBA rows (row stride 480 px, 468 rows) + crc32.
     * Shipped faces carry a 466x466 valid area at the top-left, the remaining 14 columns and 2 bottom rows are zero.
     */
    fun makeViewImg(pixels: IntArray, width: Int = 480, height: Int = 468): ByteArray {
        val body = ByteArray(width * height * 4)
        var p = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val c = pixels[y * width + x]
                body[p++] = ((c ushr 16) and 0xFF).toByte()
                body[p++] = ((c ushr 8) and 0xFF).toByte()
                body[p++] = (c and 0xFF).toByte()
                body[p++] = ((c ushr 24) and 0xFF).toByte()
            }
        }
        val crc = java.util.zip.CRC32()
        crc.update(body)
        val out = ByteArrayOutputStream()
        val h = ByteArray(12)
        putU16(h, 0, width); putU16(h, 2, height)
        putU32(h, 4, 1); putU32(h, 8, body.size + 4)
        out.write(h); out.write(body)
        val tail = ByteArray(4)
        putU32(tail, 0, (crc.value and 0xFFFFFFFFL).toInt())
        out.write(tail)
        return out.toByteArray()
    }

    // ---- PNG atlas (bin/res/drawable/pic.bin) ----

    fun parseAtlas(blob: ByteArray): List<ByteArray> {
        if (blob.size < 20) throw FormatException("atlas too small")
        val count = u32(blob, 4)
        val dataStart = u32(blob, 8)
        if (count <= 0 || count > 20000) throw FormatException("bad atlas count $count")
        val offs = IntArray(count)
        offs[0] = dataStart
        for (k in 0 until count - 1) {
            offs[k + 1] = u32(blob, 20 + 16 * k + 4)
        }
        val out = ArrayList<ByteArray>(count)
        for (k in 0 until count) {
            val s = offs[k]
            val e = if (k + 1 < count) offs[k + 1] else blob.size
            if (s < 0 || e > blob.size || e < s) throw FormatException("bad atlas offset at $k")
            out.add(blob.copyOfRange(s, e))
        }
        return out
    }

    fun packAtlas(pngs: List<ByteArray>, width: Int = 468, height: Int = 468): ByteArray {
        require(pngs.isNotEmpty()) { "empty atlas" }
        val n = pngs.size
        val dataStart = 20 + 16 * (n - 1) + 4
        val offs = IntArray(n)
        var cur = dataStart
        for (k in 0 until n) {
            offs[k] = cur
            cur += pngs[k].size
        }
        val out = ByteArray(cur)
        putU32(out, 0, cur); putU32(out, 4, n); putU32(out, 8, dataStart)
        putU16(out, 12, width); putU16(out, 14, height)
        putU32(out, 16, 0)
        var c = 20
        for (k in 0 until n - 1) {
            val png = pngs[k + 1]
            val nw = if (png.size >= 24) pngW(png) else 0
            val nh = if (png.size >= 24) pngH(png) else 0
            putU32(out, c, pngs[k].size)
            putU32(out, c + 4, offs[k + 1])
            putU32(out, c + 8, (nw and 0xFFFF) or ((nh and 0xFFFF) shl 16))
            putU32(out, c + 12, 0)
            c += 16
        }
        putU32(out, c, pngs[n - 1].size)
        var p = dataStart
        for (png in pngs) {
            System.arraycopy(png, 0, out, p, png.size)
            p += png.size
        }
        return out
    }

    private fun beU32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun pngW(p: ByteArray): Int = beU32(p, 16)
    private fun pngH(p: ByteArray): Int = beU32(p, 20)

    fun previewPng(data: ByteArray): ByteArray? {
        val blocks = parse(data)
        for (cand in listOf("bin/preview.bin", "images/preview.png")) {
            val raw = find(blocks, cand) ?: continue
            if (raw.size >= 8 && raw[0] == 0x89.toByte() && raw[1] == 'P'.code.toByte()) return raw
            var idx = -1
            for (i in 0 until raw.size - 8) {
                if (raw[i] == 0x89.toByte() && raw[i + 1] == 'P'.code.toByte() &&
                    raw[i + 2] == 'N'.code.toByte() && raw[i + 3] == 'G'.code.toByte()
                ) { idx = i; break }
            }
            if (idx >= 0) {
                // PNG ends at IEND + 4-byte CRC
                for (i in raw.size - 12 downTo idx + 4) {
                    if (raw[i] == 'I'.code.toByte() && raw[i + 1] == 'E'.code.toByte() &&
                        raw[i + 2] == 'N'.code.toByte() && raw[i + 3] == 'D'.code.toByte()
                    ) return raw.copyOfRange(idx, i + 8)
                }
                return raw.copyOfRange(idx, raw.size)
            }
        }
        return null
    }

    data class Info(
        val fileSize: Int,
        val blocks: Int,
        val crcValid: Boolean,
        val uniqueId: String,
        val name: String,
        val packageName: String,
        val wireFileName: String,
        val hasScript: Boolean,
        val issues: List<String>,
        val ok: Boolean,
    )

    fun validate(data: ByteArray, fileName: String? = null): Info {
        val issues = ArrayList<String>()
        val blocks = try {
            parse(data)
        } catch (e: Exception) {
            return Info(data.size, 0, false, "", "", "", "", false, listOf(e.message ?: "parse error"), false)
        }
        var crcOk = blocks.all { it.crcOk }
        val names = blocks.flatMap { b -> b.entries.map { it.name } }
        if (names.size != names.toSet().size) issues.add("duplicate entry name")
        val mainJs = find(blocks, "bin/script/main.js")
        val hasScript = mainJs != null && mainJs.isNotEmpty()
        val uuid = settingUuid(find(blocks, "bin/setting.bin"))
        if (uuid == null) issues.add("missing/invalid uniqueId in bin/setting.bin")
        val aod = find(blocks, "bin/aod/setting.bin")
        if (aod != null && settingUuid(aod) != uuid) issues.add("bin/aod/setting.bin uuid mismatch")
        if (hasScript) {
            if (blocks.size != 1) issues.add("script face must be a single block (has ${blocks.size})")
            if (names.count { it == "bin/script/main.js" } != 1) issues.add("bin/script/main.js must be unique")
            if (find(blocks, "bin/style0.bin") != null || find(blocks, "bin/aod/style0.bin") != null) {
                issues.add("script face must not contain style0.bin")
            }
        }
        var name = ""
        val f = find(blocks, "bin/font_cn0.bin")
        if (f != null && f.size > 40) {
            val n = u32(f, 24)
            if (n in 1..(f.size - 40)) name = String(f, 40, n, Charsets.UTF_8)
        }
        val legacyPkg = if (uuid != null) packageForSuffix(uuid.substring(0, 10)) else ""
        var pkg = legacyPkg
        if (uuid != null) {
            val hinted = fileName?.let { SCRIPT_PKG_RE.matchEntire(it) }
            if (hinted != null && md5Hex(packageForSuffix(hinted.groupValues[1])) == uuid) {
                pkg = packageForSuffix(hinted.groupValues[1])
            }
        }
        return Info(
            fileSize = data.size,
            blocks = blocks.size,
            crcValid = crcOk,
            uniqueId = uuid ?: "",
            name = name,
            packageName = pkg,
            wireFileName = if (pkg.isNotEmpty()) "$pkg.bin" else "",
            hasScript = hasScript,
            issues = issues,
            ok = crcOk && uuid != null && hasScript && issues.isEmpty(),
        )
    }
}
