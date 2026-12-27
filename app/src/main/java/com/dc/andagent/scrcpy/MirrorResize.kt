package com.dc.andagent.scrcpy

import com.dc.andagent.tools.AdbScrcpyToolSpec

/**
 * 旋转后服务器以新分辨率重启编码器，只重发 config 包（SPS/PPS，不带 12B codec-meta 头）。
 * 这里从 config 包里的 SPS 探测新尺寸，驱动解码器重建与浮窗触控映射同步。
 */
object MirrorResize {
    data class Target(val width: Int, val height: Int)

    /** config 包里的 SPS 尺寸与当前不同才返回 Target；同尺寸/坏包返回 null。 */
    fun target(currentW: Int, currentH: Int, configPacket: ByteArray): Target? {
        val sps = AdbScrcpyToolSpec.findSpsPps(configPacket)?.first ?: return null
        val dim = H264Sps.dimensions(sps) ?: return null
        if (dim.width == currentW && dim.height == currentH) return null
        return Target(dim.width, dim.height)
    }
}
