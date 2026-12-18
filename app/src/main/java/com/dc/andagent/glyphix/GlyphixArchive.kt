package com.dc.andagent.glyphix

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * 极简 tar.gz 解包（纯 Kotlin/JDK，无第三方依赖），只覆盖我们自产载荷用到的结构：
 * ustar 模式、常规文件/目录、GNU longname ('L')、PAX 扩展头 ('x'/'g' 跳过)。
 * 所有条目路径都做越界校验（绝对路径 / .. / 符号链接一律拒绝或跳过）。
 */
object GlyphixArchive {

    class ExtractReport(val files: Int, val dirs: Int, val skipped: Int)

    fun extractTarGz(input: InputStream, destDir: File): ExtractReport {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath + File.separator
        var files = 0
        var dirs = 0
        var skipped = 0
        GZIPInputStream(input).use { gz ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            var pendingPaxPath: String? = null
            while (true) {
                if (!readFully(gz, header)) break
                if (header.all { it == 0.toByte() }) break
                val type = header[156].toInt().toChar()
                val size = parseSize(header)
                var name = readString(header, 0, 100)
                val prefix = readString(header, 345, 155)
                if (prefix.isNotEmpty() && header[257].toInt() == 'u'.code) name = "$prefix/$name"
                if (pendingLongName != null) {
                    name = pendingLongName
                    pendingLongName = null
                }
                if (pendingPaxPath != null) {
                    name = pendingPaxPath
                    pendingPaxPath = null
                }
                val data = if (size > 0 && size < 64 * 1024 * 1024) readExact(gz, size.toInt()) else {
                    skipExact(gz, size)
                    ByteArray(0)
                }
                skipPadding(gz, size)
                when (type) {
                    'L' -> { // GNU longname
                        pendingLongName = data.toString(Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                    'x' -> { // PAX 扩展头
                        pendingPaxPath = parsePaxPath(data)
                        continue
                    }
                    'g' -> continue
                    '5' -> { // 目录
                        val dirTarget = safeTarget(destDir, destCanonical, name)
                        if (dirTarget == null) {
                            skipped++
                            continue
                        }
                        dirTarget.mkdirs()
                        dirs++
                    }
                    '0', '\u0000' -> { // 文件
                        val fileTarget = safeTarget(destDir, destCanonical, name)
                        if (fileTarget == null) {
                            skipped++
                            continue
                        }
                        fileTarget.parentFile?.mkdirs()
                        fileTarget.writeBytes(data)
                        // 保留可执行位（tar 头第 100..107 字节是八进制 mode）
                        runCatching {
                            val mode = readString(header, 100, 8).trim().toIntOrNull(8) ?: 644
                            if (mode and 0x49 != 0) fileTarget.setExecutable(true, false)
                        }
                        files++
                    }
                    else -> skipped++ // 符号链接/硬链接等：载荷里不使用
                }
            }
        }
        return ExtractReport(files, dirs, skipped)
    }

    private fun parsePaxPath(data: ByteArray): String? {
        val text = data.toString(Charsets.UTF_8)
        for (rec in text.split('\n')) {
            val sp = rec.indexOf(' ')
            if (sp <= 0) continue
            val body = rec.substring(sp + 1)
            if (body.startsWith("path=")) return body.removePrefix("path=")
        }
        return null
    }

    private fun safeTarget(destDir: File, destCanonical: String, rawName: String): File? {
        var name: String = rawName.filter { it != '\u0000' }
        while (name.length >= 2 && name.substring(0, 2) == "./") name = name.substring(2)
        if (name.isEmpty()) return null
        if (name[0] == '/') return null
        if (name.split('/').any { it == ".." }) return null
        val target = File(destDir, name)
        val canonical: String = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!canonical.startsWith(destCanonical)) return null
        return target
    }

    private fun readString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val limit = minOf(buf.size, off + len)
        while (end < limit && buf[end].toInt() != 0) end++
        return String(buf, off, end - off, Charsets.UTF_8)
    }

    private fun parseSize(header: ByteArray): Long {
        // GNU base-256 扩展（首位 0x80）：大文件用，正常 tar 不走这里
        if (header[124].toInt() and 0x80 != 0) {
            var v = 0L
            for (i in 128..135) v = (v shl 8) or (header[i].toLong() and 0xff)
            return v
        }
        val s = readString(header, 124, 12).trim()
        return s.toLongOrNull(8) ?: 0L
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    /** CR 容器魔数判定（Glyphix .pkg 前两字节固定 "CR"）。 */
    fun isPkgMagic(head: ByteArray?): Boolean =
        head != null && head.size >= 2 &&
            head[0] == 'C'.code.toByte() && head[1] == 'R'.code.toByte()

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val out = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = input.read(out, off, size - off)
            if (n < 0) throw EOFException("tar 数据截断")
            off += n
        }
        return out
    }

    private fun skipExact(input: InputStream, size: Long) {
        var left = size
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("tar 数据截断")
            left -= n
        }
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val pad = ((512 - (size % 512)) % 512).toInt()
        if (pad > 0) skipExact(input, pad.toLong())
    }
}
