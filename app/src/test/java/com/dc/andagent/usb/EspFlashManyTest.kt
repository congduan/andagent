package com.dc.andagent.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * R153: EspFlasher.flashMany 脚本化 fake 串口全流程测试。
 * 覆盖无复位/复位策略、AUTO 回退、flash size 来源、多镜像单会话、stub/ROM FLASH_END 位置、
 * MD5 逐镜像校验、块重试。
 */
class EspFlashManyTest {

    private class ManyScriptedSerial(
        private val chipId: Int = 9,                 // ESP32-S3
        private val syncGate: Int = 0,               // SYNC 仅在 controlCalls.size >= gate 时应答
        private val stubEnabled: Boolean = false,
        private val failBlockSeq: Int = -1,
        private val failBlockAlways: Boolean = false,
        private val corruptMd5ForOffset: Int? = null,
    ) : EspSerialIo {
        private var pending = ByteArray(0)
        private var currentOffset = 0
        private val blockAttempts = HashMap<Int, Int>()
        val ops = mutableListOf<Int>()
        val controlCalls = mutableListOf<Pair<Boolean, Boolean>>()
        val flashBegins = mutableListOf<ByteArray>()
        val flashEnds = mutableListOf<ByteArray>()
        val spiSetParams = mutableListOf<ByteArray>()
        val md5Reqs = mutableListOf<ByteArray>()
        val flashDataAttempts = mutableListOf<Int>()
        val flashByOffset = HashMap<Int, ByteArrayOutputStream>()
        var stubStarted = false
        var memEndCount = 0

        fun control(dtr: Boolean, rts: Boolean) { controlCalls += dtr to rts }

        override fun read(buf: ByteArray, timeoutMs: Int): Int {
            if (pending.isEmpty()) return 0
            val n = minOf(buf.size, pending.size)
            pending.copyInto(buf, 0, 0, n)
            pending = pending.copyOfRange(n, pending.size)
            return n
        }

        override fun write(frame: ByteArray): Int {
            val payload = EspFlashCodec.slipDecode(frame)
            val op = payload[1].toInt() and 0xff
            val data = payload.copyOfRange(8, payload.size)
            ops += op
            when (op) {
                EspCmd.SYNC -> if (controlCalls.size >= syncGate) pending += response(op, value = 0x12345678)
                EspCmd.GET_SECURITY_INFO -> {
                    val info = ByteArray(20).also { EspFlashCodec.putLe32(it, 12, chipId) }
                    pending += response(op, body = info + byteArrayOf(0, 0))
                }
                EspCmd.MEM_END -> {
                    memEndCount++
                    pending += response(op)
                    if (stubEnabled) {
                        stubStarted = true
                        pending += EspFlashCodec.slipEncode(EspStubLoader.OHAI)
                    }
                }
                EspCmd.MEM_BEGIN, EspCmd.MEM_DATA -> pending += response(op)
                EspCmd.CHANGE_BAUDRATE -> pending += response(op)
                EspCmd.SPI_ATTACH -> pending += response(op)
                EspCmd.SPI_SET_PARAMS -> { spiSetParams += data; pending += response(op) }
                EspCmd.FLASH_BEGIN -> {
                    flashBegins += data
                    currentOffset = EspFlashCodec.le32(data, 12)
                    flashByOffset.getOrPut(currentOffset) { ByteArrayOutputStream() }
                    pending += response(op)
                }
                EspCmd.FLASH_DATA -> {
                    val seq = EspFlashCodec.le32(data, 4)
                    val count = (blockAttempts[seq] ?: 0) + 1
                    blockAttempts[seq] = count
                    flashDataAttempts += seq
                    val fail = seq == failBlockSeq && (failBlockAlways || count <= 2)
                    if (fail) {
                        pending += response(op, body = byteArrayOf(1, 0x03))
                    } else {
                        val block = data.copyOfRange(16, data.size)
                        flashByOffset[currentOffset]!!.write(block)
                        pending += response(op)
                    }
                }
                EspCmd.FLASH_END -> { flashEnds += data; pending += response(op) }
                EspCmd.SPI_FLASH_MD5 -> {
                    md5Reqs += data
                    val addr = EspFlashCodec.le32(data, 0)
                    val size = EspFlashCodec.le32(data, 4)
                    val all = flashByOffset[addr]?.toByteArray() ?: ByteArray(0)
                    val image = all.copyOfRange(0, minOf(size, all.size))
                    val digest = MessageDigest.getInstance("MD5").digest(image)
                    val body = if (corruptMd5ForOffset == addr) {
                        ("00000000000000000000000000000000").toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0)
                    } else if (stubStarted) {
                        digest + byteArrayOf(0, 0)
                    } else {
                        EspFlashCodec.hex(digest).toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0)
                    }
                    pending += response(op, body = body)
                }
                else -> pending += response(op)
            }
            return frame.size
        }

        private fun response(opRet: Int, value: Int = 0, body: ByteArray = byteArrayOf(0, 0)): ByteArray {
            val h = ByteArray(8)
            h[0] = 0x01; h[1] = opRet.toByte()
            EspFlashCodec.putLe16(h, 2, body.size)
            EspFlashCodec.putLe32(h, 4, value)
            return EspFlashCodec.slipEncode(h + body)
        }
    }

    /** 最小 stub（一段 10B），仅用于验证 stub 路径的 FLASH_END / MD5 语义。 */
    private fun testStub(): EspStub = EspStub(
        9, 0x403D1234,
        listOf(EspStubSegment(0x403C0000, ByteArray(10) { (it and 0xff).toByte() })),
    )

    private fun espImage(size: Int = 1024, nibble: Int = 4): ByteArray =
        ByteArray(size) { (it % 251).toByte() }.also {
            it[0] = 0xE9.toByte()
            it[3] = (nibble shl 4).toByte()
        }

    private fun flasher(
        serial: ManyScriptedSerial,
        stub: Boolean = false,
        vidPid: Pair<Int, Int>? = null,
        onProgress: ((Int, Int, String, Int, Int) -> Unit)? = null,
    ): EspFlasher = EspFlasher(
        serial,
        { d, r -> serial.control(d, r) },
        { },
        null, null,
        if (stub) ({ testStub() }) else null,
        vidPid = vidPid,
        onProgress = onProgress,
    )

    @Test fun multiImagesInOneSessionRomModeNoResetNoMidReset() {
        val boot = espImage(2048, nibble = 4)
        val app = espImage(3000)
        val serial = ManyScriptedSerial()
        val progress = mutableListOf<Int>()
        val r = flasher(serial, onProgress = { _, _, _, written, _ -> progress += written })
            .flashMany(listOf(
                EspImageInput("bootloader.bin", 0x0, boot),
                EspImageInput("lume.bin", 0x10000, app),
            ))

        assertEquals("none", r.resetMode)
        assertEquals("rom", r.loader)
        assertEquals("ESP32-S3", r.chip)
        assertEquals(9, r.chipId)
        assertEquals(16 * 1024 * 1024, r.flashSizeBytes)
        assertEquals(2, r.images.size)
        assertTrue(r.images.all { it.verified })
        assertEquals(listOf(0x0, 0x10000), r.images.map { it.offset })
        assertEquals(2, serial.flashBegins.size)
        assertEquals(2, serial.md5Reqs.size)
        assertTrue(r.warnings.isEmpty())
        // 无复位 SYNC 直接成功 → control 只出现末尾硬复位（DTR=F,RTS=T → DTR=F,RTS=F），无中途复位
        assertEquals(EspReset.hardReset().map { it.dtr to it.rts }, serial.controlCalls)
        // ROM 模式不依赖 FLASH_END 重启（esptool ROM 分支跳过 flash_finish），启动靠末尾硬复位
        assertEquals(0, serial.flashEnds.size)
        // ROM 先 SPI_ATTACH + SPI_SET_PARAMS(16MB)
        assertEquals(listOf(EspCmd.SPI_ATTACH, EspCmd.SPI_SET_PARAMS),
            serial.ops.filter { it == EspCmd.SPI_ATTACH || it == EspCmd.SPI_SET_PARAMS })
        assertEquals(16 * 1024 * 1024, EspFlashCodec.le32(serial.spiSetParams.single(), 4))
        assertTrue(serial.ops.indexOf(EspCmd.SPI_SET_PARAMS) < serial.ops.indexOf(EspCmd.FLASH_BEGIN))
        assertTrue(progress.isNotEmpty())
    }

    @Test fun flashSizeFromBootloaderHeaderExplicitOverrideAndDefault() {
        // nibble 2 → 4MB
        val a = ManyScriptedSerial()
        val ra = flasher(a).flashMany(listOf(EspImageInput("bootloader.bin", 0, espImage(1024, nibble = 2))))
        assertEquals(4 * 1024 * 1024, ra.flashSizeBytes)
        assertEquals(4 * 1024 * 1024, EspFlashCodec.le32(a.spiSetParams.single(), 4))

        // 显式 flashSizeBytes 优先于 bootloader 头
        val b = ManyScriptedSerial()
        val rb = flasher(b).flashMany(
            listOf(EspImageInput("bootloader.bin", 0, espImage(1024, nibble = 2))),
            flashSizeBytes = 8 * 1024 * 1024,
        )
        assertEquals(8 * 1024 * 1024, rb.flashSizeBytes)

        // 无 bootloader → 默认 16MB + warning
        val c = ManyScriptedSerial()
        val rc = flasher(c).flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(1024))))
        assertEquals(16 * 1024 * 1024, rc.flashSizeBytes)
        assertTrue(rc.warnings.any { it.contains("16MB") })
    }

    @Test fun classicResetStrategyAppliedWhenNoResetSyncFails() {
        val serial = ManyScriptedSerial(syncGate = 3)   // classic 三步后才应答 SYNC
        val r = flasher(serial, vidPid = 0x1a86 to 0x7523)
            .flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(1024))))
        assertEquals("classic", r.resetMode)
        assertEquals(EspReset.enterBootloader().map { it.dtr to it.rts }, serial.controlCalls.take(3))
    }

    @Test fun autoUsbJtagResetForEsp32S3VidPid() {
        val serial = ManyScriptedSerial(syncGate = 4)   // usb-jtag 四步后才应答 SYNC
        val r = flasher(serial, vidPid = 0x303A to 0x1001)
            .flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(1024))))
        assertEquals("usb_jtag", r.resetMode)
        assertEquals(EspReset.usbJtagSerialReset().map { it.dtr to it.rts }, serial.controlCalls.take(4))
        // 收尾硬复位用 USB 变体（RTS 200ms/200ms，对照 esptool HardReset(uses_usb=True)）
        assertEquals(EspReset.hardReset(usbJtag = true).map { it.dtr to it.rts }, serial.controlCalls.takeLast(2))
    }

    @Test fun autoFallsBackToSecondStrategyWhenFirstFails() {
        // S3 VID:PID 首选 USB_JTAG(4 步) 失败，AUTO 换 CLASSIC(3 步) 后成功
        val serial = ManyScriptedSerial(syncGate = 7)
        val r = flasher(serial, vidPid = 0x303A to 0x1001)
            .flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(1024))))
        assertEquals("classic", r.resetMode)
        assertEquals(EspReset.usbJtagSerialReset().map { it.dtr to it.rts }, serial.controlCalls.take(4))
        assertEquals(EspReset.enterBootloader().map { it.dtr to it.rts }, serial.controlCalls.drop(4).take(3))
    }

    @Test fun singleImageFlashUsesUsbJtagResetWhenS3VidPid() {
        // esp_flash 单镜像路径：S3 内置 USB-JTAG（303A:1001）也应走 USB-JTAG 复位，而非 classic。
        val serial = ManyScriptedSerial()
        flasher(serial, vidPid = 0x303A to 0x1001)
            .flash(espImage(1024, nibble = 4), 0x10000, 16 * 1024 * 1024)
        assertEquals(EspReset.usbJtagSerialReset().map { it.dtr to it.rts }, serial.controlCalls.take(4))
    }

    @Test fun stubModeSendsFlashEndPerImageAndSkipsSpiSetup() {
        val serial = ManyScriptedSerial(stubEnabled = true)
        val r = flasher(serial, stub = true).flashMany(listOf(
            EspImageInput("bootloader.bin", 0x0, espImage(1024)),
            EspImageInput("lume.bin", 0x10000, espImage(20000)),
        ))
        assertEquals("stub", r.loader)
        assertTrue(r.images.all { it.verified })
        assertFalse(serial.ops.contains(EspCmd.SPI_ATTACH))
        assertFalse(serial.ops.contains(EspCmd.SPI_SET_PARAMS))
        // esptool/cmds.py:759-769：stub 每镜像 FLASH_END(false)，收尾不发 FLASH_END（由硬复位启动）
        assertEquals(2, serial.flashEnds.size)
        assertEquals(listOf(false, false).map { EspFlashCodec.hex(EspFlashCodec.flashEndParams(reboot = it)) },
            serial.flashEnds.map { EspFlashCodec.hex(it) })
    }

    @Test fun hardResetControlFailureAfterFlashIsWarningNotError() {
        // 芯片复位时 USB 端点会断开：收尾控制线写入抛 IOException 不能把已成功的烧录判成失败。
        val serial = ManyScriptedSerial()
        val throwing = EspFlasher(
            serial,
            { _, _ -> throw java.io.IOException("USB control 0x22 失败: -1") },
            { }, null, null, null,
        )
        val r = throwing.flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(1024))))
        assertTrue(r.images.single().verified)
        assertTrue(r.warnings.any { it.contains("硬复位") })
    }

    @Test fun blockRetriesThreeTimesThenReportsImageAndBlock() {
        // 瞬时失败 2 次后成功
        val transient = ManyScriptedSerial(failBlockSeq = 1)
        val ok = flasher(transient).flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(2048))))
        assertTrue(ok.images.single().verified)
        assertEquals(3, transient.flashDataAttempts.count { it == 1 })

        // 持续失败：3 次重试后报错，消息含镜像名/偏移/块号
        val persistent = ManyScriptedSerial(failBlockSeq = 1, failBlockAlways = true)
        try {
            flasher(persistent).flashMany(listOf(EspImageInput("lume.bin", 0x10000, espImage(2048))))
            fail("期望抛出 EspFlashException")
        } catch (e: EspFlashException) {
            assertTrue(e.message!!.contains("lume.bin"))
            assertTrue(e.message!!.contains("0x10000"))
            assertTrue(e.message!!.contains("块 1/"))
            assertTrue(e.message!!.contains("重试 3 次"))
        }
        assertEquals(3, persistent.flashDataAttempts.count { it == 1 })
    }

    @Test fun md5MismatchIsReportedAsWarningAndVerifiedFalse() {
        val serial = ManyScriptedSerial(corruptMd5ForOffset = 0x10000)
        val r = flasher(serial).flashMany(listOf(
            EspImageInput("bootloader.bin", 0x0, espImage(1024)),
            EspImageInput("lume.bin", 0x10000, espImage(1024)),
        ))
        assertTrue(r.images[0].verified)
        assertFalse(r.images[1].verified)
        assertTrue(r.warnings.any { it.contains("MD5 校验失败") && it.contains("lume.bin") })
    }
}
