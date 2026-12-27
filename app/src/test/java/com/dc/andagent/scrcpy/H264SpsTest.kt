package com.dc.andagent.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * H264Sps 解析器单测：真实 H.264 编码向量（含 4 字节起始码与 00 00 03 防竞争字节），
 * 覆盖 Baseline/High/Main profile、frame_cropping、3 字节起始码、裸 NAL 与各类坏输入。
 */
class H264SpsTest {
    private fun hex(s: String): ByteArray =
        s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun dim(s: ByteArray) = H264Sps.dimensions(s)

    // 4 个真实向量（宽高已用独立解析器反解确认）
    private val sps1080x2400 = "000000016742c032d90044012de5f011000003000100000300020f183248"
    private val sps2400x1080 = "000000016742c032d900258089f97011000003000100000300020f183248"
    private val sps1280x720 = "000000016764001facd9405005bb011000000300100000030020f1831960"
    private val sps720x1280 = "00000001674d401feca05a050d80880000030008000003001078c18cb0"

    @Test fun baselineCropped1080x2400() {
        // Constrained Baseline(66)，1080/2400 非 16 倍数 → 命中 frame_cropping
        assertEquals(H264Sps.Dim(1080, 2400), dim(hex(sps1080x2400)))
    }

    @Test fun baselineCropped2400x1080() {
        assertEquals(H264Sps.Dim(2400, 1080), dim(hex(sps2400x1080)))
    }

    @Test fun highProfile1280x720() {
        // High(100)，走 high 分支额外字段
        assertEquals(H264Sps.Dim(1280, 720), dim(hex(sps1280x720)))
    }

    @Test fun mainProfile720x1280() {
        assertEquals(H264Sps.Dim(720, 1280), dim(hex(sps720x1280)))
    }

    @Test fun accepts3ByteStartCode() {
        val three = sps1080x2400.replaceFirst("00000001", "000001")
        assertEquals(H264Sps.Dim(1080, 2400), dim(hex(three)))
    }

    @Test fun acceptsRawNalWithoutStartCode() {
        val raw = sps1280x720.removePrefix("00000001")
        assertEquals(H264Sps.Dim(1280, 720), dim(hex(raw)))
    }

    @Test fun rejectsPpsNal() {
        // 把 1080x2400 向量首字节 67(SPS) 改成 68(PPS) → 非 NAL type 7
        val pps = hex(sps1080x2400).also { it[4] = 0x68.toByte() }
        assertNull(dim(pps))
    }

    @Test fun rejectsEmptyArray() {
        assertNull(dim(ByteArray(0)))
    }

    @Test fun rejectsTruncatedSps() {
        // 截到 8 字节：连 pic_width/height 字段都读不到。
        val full = hex(sps1080x2400)
        assertNull(dim(full.copyOfRange(0, 8)))
    }

    @Test fun rejectsHalfTruncatedSps() {
        // 截到一半（15 字节）：尺寸字段已齐，但 VUI 未读完。
        val full = hex(sps1080x2400)
        assertNull(dim(full.copyOfRange(0, full.size / 2)))
    }

    @Test fun rejectsTruncatedTrailingByte() {
        // 去掉最后一个字节：VUI 尾部与 rbsp trailing bits 被破坏。
        val full = hex(sps1080x2400)
        assertNull(dim(full.copyOfRange(0, full.size - 1)))
    }

    @Test fun rejectsTrailingStopBitClear() {
        // 该向量末字节 0x48（0100 1000）= 停止位 1 + 3 个补齐 0；改成 0x40 即停止位为 0，
        // 单独锁住 rbsp_trailing_bits 停止位校验（VUI 仍完整可解析）。
        val bad = hex(sps1080x2400.removeSuffix("48") + "40")
        assertNull(dim(bad))
    }

    @Test fun rejectsNonZeroBitsAfterStopBit() {
        // 合法 SPS 末尾追加 0x01：停止位之后还有非零位，尾部校验必须拒绝。
        val bad = hex(sps1080x2400) + byteArrayOf(0x01)
        assertNull(dim(bad))
    }

    @Test fun rejectsForbiddenZeroBit() {
        // NAL header 0x67 → 0xe7：forbidden_zero_bit = 1。
        val bad = hex(sps1080x2400).also { it[4] = 0xe7.toByte() }
        assertNull(dim(bad))
    }

    @Test fun rejectsZeroNalRefIdc() {
        // NAL header 0x67 → 0x07：nal_ref_idc = 0，nal_unit_type 仍为 7。
        val bad = hex(sps1080x2400).also { it[4] = 0x07.toByte() }
        assertNull(dim(bad))
    }

    @Test fun rejectsIllegalChromaFormatIdc() {
        // 1280x720 High profile 向量改位构造 chroma_format_idc = 4。
        val bad = "000000016764001f97365014016ec044000003000400000300083c60c65800"
        assertNull(dim(hex(bad)))
    }

    @Test fun acceptsMonochromeChromaFormat() {
        // 1280x720 High profile 向量改位构造 chroma_format_idc = 0（4:0:0）。
        val mono = "000000016764001ff365014016ec044000000300400000030083c60c6580"
        assertEquals(H264Sps.Dim(1280, 720), dim(hex(mono)))
    }

    @Test fun accepts422ChromaFormat() {
        // 1280x720 High profile 向量改位构造 chroma_format_idc = 2（4:2:2）。
        val c422 = "000000016764001fbcd9405005bb011000000300100000030020f1831960"
        assertEquals(H264Sps.Dim(1280, 720), dim(hex(c422)))
    }

    @Test fun rejectsAllZeroBytes() {
        assertNull(dim(ByteArray(32)))
    }
}
