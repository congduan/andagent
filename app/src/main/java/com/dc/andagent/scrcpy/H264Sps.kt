package com.dc.andagent.scrcpy

/**
 * H.264 SPS 解析器（纯 JVM，可 JVM 单测）：解析可见宽高，
 * 用于旋转后服务器重发 config 包时探测分辨率变化。
 *
 * 解析范围 = 到 VUI 与 rbsp trailing bits 为止的完整 SPS 语法校验
 * （为保证截断/损坏 SPS 被拒），不解析 slice 层。
 *
 * 规范依据：ITU-T H.264 7.3.2.1.1（SPS RBSP 语法）、7.4.2.1.1（裁剪与宽高推导）、
 * E.1.1（VUI 参数）与 E.1.2（HRD 参数）。
 */
object H264Sps {
    data class Dim(val width: Int, val height: Int)

    private val HIGH_PROFILES = setOf(
        100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135,
    )

    /** 解析失败/越界/截断一律返回 null，绝不抛异常。 */
    fun dimensions(sps: ByteArray): Dim? = try {
        parse(sps)
    } catch (_: Exception) {
        null
    }

    private fun parse(sps: ByteArray): Dim? {
        if (sps.isEmpty()) return null
        // 兼容 3 字节（00 00 01）/ 4 字节（00 00 00 01）起始码与裸 NAL（首字节即 NAL header）。
        val nalStart = when {
            sps.size >= 4 && sps[0] == 0.toByte() && sps[1] == 0.toByte() &&
                sps[2] == 0.toByte() && sps[3] == 1.toByte() -> 4
            sps.size >= 3 && sps[0] == 0.toByte() && sps[1] == 0.toByte() &&
                sps[2] == 1.toByte() -> 3
            else -> 0
        }
        if (nalStart >= sps.size) return null
        val header = sps[nalStart].toInt() and 0xff
        // forbidden_zero_bit 必须为 0；SPS 规范要求 nal_ref_idc != 0；nal_unit_type 必须为 7。
        if (((header shr 7) and 1) != 0) return null
        if (((header shr 5) and 3) == 0) return null
        if ((header and 0x1f) != 7) return null
        val rbsp = removeEmulationPrevention(sps, nalStart + 1)
        val r = BitReader(rbsp)

        val profileIdc = r.bits(8)
        r.bits(8) // constraint_set flags
        r.bits(8) // level_idc
        r.ue() // seq_parameter_set_id

        var chromaFormatIdc = 1 // 非 high profile 默认 4:2:0
        if (profileIdc in HIGH_PROFILES) {
            chromaFormatIdc = r.ue()
            if (chromaFormatIdc !in 0..3) return null
            if (chromaFormatIdc == 3) r.bits(1) // separate_colour_plane_flag
            val bitDepthLumaMinus8 = r.ue()
            if (bitDepthLumaMinus8 !in 0..6) return null
            val bitDepthChromaMinus8 = r.ue()
            if (bitDepthChromaMinus8 !in 0..6) return null
            r.bits(1) // qpprime_y_zero_transform_bypass_flag
            val scalingMatrixPresent = r.bits(1)
            if (scalingMatrixPresent == 1) {
                val listCount = if (chromaFormatIdc == 3) 12 else 8
                for (i in 0 until listCount) {
                    val present = r.bits(1)
                    if (present == 1) {
                        val size = if (i < 6) 16 else 64
                        var lastScale = 8
                        var nextScale = 8
                        for (j in 0 until size) {
                            if (nextScale != 0) {
                                val deltaScale = r.se()
                                if (deltaScale !in -128..127) return null
                                nextScale = (lastScale + deltaScale + 256) % 256
                            }
                            lastScale = if (nextScale == 0) lastScale else nextScale
                        }
                    }
                }
            }
        }

        r.ue() // log2_max_frame_num_minus4
        val picOrderCntType = r.ue()
        if (picOrderCntType !in 0..2) return null
        if (picOrderCntType == 0) {
            r.ue() // log2_max_pic_order_cnt_lsb_minus4
        } else if (picOrderCntType == 1) {
            r.bits(1) // delta_pic_order_always_zero_flag
            r.se() // offset_for_non_ref_pic
            r.se() // offset_for_top_to_bottom_field
            val cycleLen = r.ue()
            if (cycleLen > 255) return null // 规范范围 0..255，防异常循环
            for (i in 0 until cycleLen) r.se()
        }
        r.ue() // max_num_ref_frames
        r.bits(1) // gaps_in_frame_num_value_allowed_flag

        val widthInMbsMinus1 = r.ue()
        val heightInMapUnitsMinus1 = r.ue()
        val frameMbsOnlyFlag = r.bits(1)
        if (frameMbsOnlyFlag == 0) r.bits(1) // mb_adaptive_frame_field_flag
        r.bits(1) // direct_8x8_inference_flag

        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        if (r.bits(1) == 1) {
            cropLeft = r.ue()
            cropRight = r.ue()
            cropTop = r.ue()
            cropBottom = r.ue()
        }

        // VUI 与 rbsp_trailing_bits：完整校验 SPS 尾部，拒绝截断/损坏的包。
        val vuiParametersPresentFlag = r.bits(1)
        if (vuiParametersPresentFlag == 1) parseVuiParameters(r)
        if (!validateRbspTrailingBits(r)) return null

        val subWidthC = when (chromaFormatIdc) {
            0, 3 -> 1
            else -> 2 // 1（4:2:0）/2（4:2:2）
        }
        val subHeightC = when (chromaFormatIdc) {
            0, 2, 3 -> 1
            else -> 2 // 1（4:2:0）
        }
        val cropUnitX = if (chromaFormatIdc == 0) 1 else subWidthC
        val cropUnitY = (if (chromaFormatIdc == 0) 1 else subHeightC) * (2 - frameMbsOnlyFlag)
        val width = (widthInMbsMinus1.toLong() + 1L) * 16L - (cropLeft.toLong() + cropRight.toLong()) * cropUnitX
        val height = (2L - frameMbsOnlyFlag) * (heightInMapUnitsMinus1.toLong() + 1L) * 16L -
            (cropTop.toLong() + cropBottom.toLong()) * cropUnitY
        if (width !in 1L..4096L || height !in 1L..4096L) return null
        return Dim(width.toInt(), height.toInt())
    }

    /** ITU-T H.264 E.1.1 vui_parameters()；读到的值只用于控制后续读取。 */
    private fun parseVuiParameters(r: BitReader) {
        val aspectRatioInfoPresentFlag = r.bits(1)
        if (aspectRatioInfoPresentFlag == 1) {
            val aspectRatioIdc = r.bits(8)
            if (aspectRatioIdc == 255) { // Extended_SAR
                r.bits(16) // sar_width
                r.bits(16) // sar_height
            }
        }
        val overscanInfoPresentFlag = r.bits(1)
        if (overscanInfoPresentFlag == 1) r.bits(1) // overscan_appropriate_flag
        val videoSignalTypePresentFlag = r.bits(1)
        if (videoSignalTypePresentFlag == 1) {
            r.bits(3) // video_format
            r.bits(1) // video_full_range_flag
            val colourDescriptionPresentFlag = r.bits(1)
            if (colourDescriptionPresentFlag == 1) {
                r.bits(8) // colour_primaries
                r.bits(8) // transfer_characteristics
                r.bits(8) // matrix_coefficients
            }
        }
        val chromaLocInfoPresentFlag = r.bits(1)
        if (chromaLocInfoPresentFlag == 1) {
            r.ue() // chroma_sample_loc_type_top_field
            r.ue() // chroma_sample_loc_type_bottom_field
        }
        val timingInfoPresentFlag = r.bits(1)
        if (timingInfoPresentFlag == 1) {
            r.bits(32) // num_units_in_tick
            r.bits(32) // time_scale
            r.bits(1) // fixed_frame_rate_flag
        }
        val nalHrdParametersPresentFlag = r.bits(1)
        if (nalHrdParametersPresentFlag == 1) parseHrdParameters(r)
        val vclHrdParametersPresentFlag = r.bits(1)
        if (vclHrdParametersPresentFlag == 1) parseHrdParameters(r)
        if (nalHrdParametersPresentFlag == 1 || vclHrdParametersPresentFlag == 1) {
            r.bits(1) // low_delay_hrd_flag
        }
        r.bits(1) // pic_struct_present_flag
        val bitstreamRestrictionFlag = r.bits(1)
        if (bitstreamRestrictionFlag == 1) {
            r.bits(1) // motion_vectors_over_pic_boundaries_flag
            r.ue() // max_bytes_per_pic_denom
            r.ue() // max_bits_per_mb_denom
            r.ue() // log2_max_mv_length_horizontal
            r.ue() // log2_max_mv_length_vertical
            r.ue() // max_num_reorder_frames
            r.ue() // max_dec_frame_buffering
        }
    }

    /** ITU-T H.264 E.1.2 hrd_parameters()。 */
    private fun parseHrdParameters(r: BitReader) {
        val cpbCntMinus1 = r.ue()
        if (cpbCntMinus1 > 31) throw IllegalArgumentException("cpb_cnt_minus1 out of range")
        r.bits(4) // bit_rate_scale
        r.bits(4) // cpb_size_scale
        for (i in 0..cpbCntMinus1) {
            r.ue() // bit_rate_value_minus1
            r.ue() // cpb_size_value_minus1
            r.bits(1) // cbr_flag
        }
        r.bits(5) // initial_cpb_removal_delay_length_minus1
        r.bits(5) // cpb_removal_delay_length_minus1
        r.bits(5) // dpb_output_delay_length_minus1
        r.bits(5) // time_offset_length
    }

    /** rbsp_trailing_bits(): 一个 '1' 停止位 + 到缓冲区末尾全 '0'。 */
    private fun validateRbspTrailingBits(r: BitReader): Boolean {
        if (r.bits(1) != 1) return false
        while (!r.atEnd()) {
            if (r.bits(1) != 0) return false
        }
        return true
    }

    /** 剥掉防竞争字节：`00 00 03` → 丢弃 03，返回 NAL payload 的 RBSP。 */
    private fun removeEmulationPrevention(src: ByteArray, from: Int): ByteArray {
        val out = ByteArray(src.size - from)
        var n = 0
        var zeros = 0
        var i = from
        while (i < src.size) {
            val b = src[i].toInt() and 0xff
            if (zeros >= 2 && b == 3) {
                zeros = 0
                i++
                continue
            }
            out[n++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
            i++
        }
        return out.copyOf(n)
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0
        private val totalBits = data.size * 8

        fun atEnd(): Boolean = pos >= totalBits

        fun bits(n: Int): Int {
            if (n < 0 || n > 32) throw IllegalArgumentException("invalid bit count")
            var v = 0
            for (i in 0 until n) {
                if (pos >= totalBits) throw IndexOutOfBoundsException("eof")
                val byte = data[pos ushr 3].toInt()
                val bit = (byte ushr (7 - (pos and 7))) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) {
                zeros++
                if (zeros > 32) throw IllegalArgumentException("ue overflow")
            }
            if (zeros == 0) return 0
            val suffix = bits(zeros).toLong() and 0xFFFFFFFFL
            val value = (1L shl zeros) - 1L + suffix
            if (value > Int.MAX_VALUE) throw IllegalArgumentException("ue too large")
            return value.toInt()
        }

        fun se(): Int {
            val v = ue()
            return if ((v and 1) == 1) v / 2 + 1 else -(v / 2)
        }
    }
}
