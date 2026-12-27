package com.dc.andagent.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 旋转后 config 包尺寸探测：同尺寸/坏包返回 null，换尺寸返回新宽高。 */
class MirrorResizeTest {
    private fun hex(s: String): ByteArray =
        s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val sps1080x2400 = "000000016742c032d90044012de5f011000003000100000300020f183248"
    // 追加一个最小 PPS NAL（00 00 00 01 68 ...），构成完整 config 包。
    private val pps = "0000000168ce3c80"
    private val config = hex(sps1080x2400 + pps)

    @Test fun sameSizeReturnsNull() {
        assertNull(MirrorResize.target(1080, 2400, config))
    }

    @Test fun changedSizeReturnsTarget() {
        assertEquals(MirrorResize.Target(1080, 2400), MirrorResize.target(2400, 1080, config))
    }

    @Test fun badPacketReturnsNull() {
        assertNull(MirrorResize.target(1080, 2400, byteArrayOf(1, 2, 3)))
    }
}
