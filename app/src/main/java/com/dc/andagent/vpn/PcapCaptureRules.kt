package com.dc.andagent.vpn

/**
 * pcap 抓包保留规则（纯 JVM，可单测）。
 *
 * 元数据模式下只保留「五元组 + 长度」：IPv4 头（含选项）+ UDP 8 字节头，
 * 丢弃 UDP 载荷（DNS 域名/应答），避免默认把用户查询内容常驻内存。
 */
object PcapCaptureRules {

    const val MAX_CAPTURE_PACKETS = 4000
    const val MAX_CAPTURE_BYTES = 8L * 1024 * 1024

    /**
     * 元数据模式应保留的字节数。
     *
     * 非 IPv4 / 长度不足 / IHL 非法时保守保留前 `min(length, 28)` 字节；
     * 合法 IPv4+UDP 保留到 UDP 头结束（`ihl*4 + 8`）；其它协议保留到 IP 头结束。
     * 结果恒在 `[0, length]`，不抛异常。
     */
    fun headerLength(ip: ByteArray, length: Int): Int {
        val len = length.coerceAtLeast(0)
        if (len == 0) return 0
        val fallback = minOf(len, 28)
        if (len < 20 || ip.size < 20) return fallback
        val version = (ip[0].toInt() shr 4) and 0x0F
        if (version != 4) return fallback
        val ihl = (ip[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > len) return fallback
        val proto = ip[9].toInt() and 0xFF
        return if (proto == 17) minOf(len, ihl + 8) else minOf(len, ihl)
    }
}
