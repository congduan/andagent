package com.dc.andagent.vpn

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** 一条 DNS 处理记录（环形缓冲，供 vpn_diag 读取）。 */
data class DnsEvent(
    val ts: Long,
    val name: String,
    val qtype: String,
    val clientIp: String,
    val result: String,
    val elapsedMs: Long,
    val answer: String? = null,
    val rule: String? = null,
)

/**
 * VPN 运行期的计数器 + 最近的 DNS 事件 + pcap 抓包缓冲。
 *
 * 全部是进程内单例，service 停止后保留统计，便于"刚断开也能看诊断"，
 * `reset()` 由 vpn_start 调用。
 */
object VpnTelemetry {

    private const val MAX_EVENTS = 1000

    private val lock = Any()

    private val packetsIn = AtomicLong()
    private val bytesIn = AtomicLong()
    private val dnsQueries = AtomicLong()
    private val dnsBlocked = AtomicLong()
    private val dnsForwarded = AtomicLong()
    private val dnsFailed = AtomicLong()
    private val writeFailures = AtomicLong()
    private val metadataOnlyPackets = AtomicLong()

    /** 是否记录完整报文载荷（DNS 域名/应答）；默认只保留五元组 + 长度元数据。 */
    @Volatile
    private var payloadCaptureFlag: Boolean = false

    val payloadCapture: Boolean
        get() = payloadCaptureFlag

    fun setPayloadCapture(on: Boolean) {
        payloadCaptureFlag = on
    }

    @Volatile
    var startedAt: Long = 0L
        private set

    @Volatile
    var stoppedAt: Long = 0L
        private set

    private val events = ArrayDeque<DnsEvent>()
    private val captured = ArrayDeque<CapturedPacket>()
    private var capturedBytes = 0L

    private data class CapturedPacket(
        val tsMs: Long,
        val ip: ByteArray,
        val outbound: Boolean,
        val origLen: Int,
        val hasPayload: Boolean,
    )

    /** 一次导出的不可变快照：报文内容、报文数与「是否真含载荷」绑定在同一时刻。 */
    class PcapExport(
        val bytes: ByteArray,
        val packets: Int,
        val payloadPackets: Int,
    ) {
        val hasPayload: Boolean get() = payloadPackets > 0
    }

    fun beginSession() {
        synchronized(lock) {
            startedAt = System.currentTimeMillis()
            stoppedAt = 0L
            events.clear()
            captured.clear()
            capturedBytes = 0L
        }
        packetsIn.set(0)
        bytesIn.set(0)
        dnsQueries.set(0)
        dnsBlocked.set(0)
        dnsForwarded.set(0)
        dnsFailed.set(0)
        writeFailures.set(0)
        metadataOnlyPackets.set(0)
    }

    fun endSession() {
        stoppedAt = System.currentTimeMillis()
    }

    fun onPacket(bytes: Int) {
        packetsIn.incrementAndGet()
        bytesIn.addAndGet(bytes.toLong())
    }

    fun onWriteFailure() {
        writeFailures.incrementAndGet()
    }

    fun recordDns(event: DnsEvent) {
        dnsQueries.incrementAndGet()
        when (event.result) {
            "blocked" -> dnsBlocked.incrementAndGet()
            "forwarded" -> dnsForwarded.incrementAndGet()
            else -> dnsFailed.incrementAndGet()
        }
        synchronized(lock) {
            events.addLast(event)
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
    }

    /**
     * 记录一个 IP 报文，供 pcap 导出。
     *
     * [payloadCapture] 为 true 时保留完整报文；否则只保留
     * [PcapCaptureRules.headerLength] 字节（五元组 + 长度），原始线长记入 origLen。
     */
    fun capture(tsMs: Long, ip: ByteArray, outbound: Boolean, length: Int = ip.size) {
        val len = length.coerceIn(0, ip.size)
        val header = PcapCaptureRules.headerLength(ip, len)
        val keep = if (payloadCapture) len else header
        val stored = ip.copyOf(keep)
        val payloadKept = keep > header
        synchronized(lock) {
            if (captured.size >= PcapCaptureRules.MAX_CAPTURE_PACKETS ||
                capturedBytes + stored.size > PcapCaptureRules.MAX_CAPTURE_BYTES
            ) {
                return
            }
            captured.addLast(CapturedPacket(tsMs, stored, outbound, len, payloadKept))
            capturedBytes += stored.size
            if (keep < len) metadataOnlyPackets.incrementAndGet()
        }
    }

    fun snapshot(): Map<String, Long> = mapOf(
        "packetsIn" to packetsIn.get(),
        "bytesIn" to bytesIn.get(),
        "dnsQueries" to dnsQueries.get(),
        "dnsBlocked" to dnsBlocked.get(),
        "dnsForwarded" to dnsForwarded.get(),
        "dnsFailed" to dnsFailed.get(),
        "writeFailures" to writeFailures.get(),
        "capturedPackets" to synchronized(lock) { captured.size.toLong() },
        "payloadPackets" to synchronized(lock) { captured.count { it.hasPayload }.toLong() },
        "metadataOnlyPackets" to metadataOnlyPackets.get(),
        "payloadCapture" to if (payloadCapture) 1L else 0L,
    )

    fun recent(limit: Int = 50): List<DnsEvent> = synchronized(lock) {
        events.toList().takeLast(limit.coerceIn(1, MAX_EVENTS))
    }

    /** 清空日志与抓包缓冲，保留累计计数。 */
    fun clearLogs() {
        synchronized(lock) {
            events.clear()
            captured.clear()
            capturedBytes = 0L
        }
    }

    /** 最近 N 条里命中次数最多的域名，用于"谁在偷偷连广告"。 */
    fun topBlocked(limit: Int = 20): List<Pair<String, Int>> = synchronized(lock) {
        events.asSequence()
            .filter { it.result == "blocked" }
            .groupingBy { it.name }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(limit.coerceIn(1, 200))
            .map { it.key to it.value }
            .toList()
    }

    /**
     * 导出标准 pcap（LINKTYPE_RAW，Wireshark 可直接打开）到内存。
     *
     * 记录头 incl_len = 实际保留字节数、orig_len = 原始线长；元数据模式下
     * caplen < len，Wireshark 会标注「[Packet size limited during capture]」。
     */
    fun exportPcapBytes(): ByteArray = serializePcap().bytes

    /** 同一次快照下的 pcap 字节、报文数与是否真含载荷（避免多次读取导致信息不一致）。 */
    fun exportPcapSnapshot(): PcapExport = serializePcap()

    /**
     * 导出标准 pcap 到文件。
     * @return 写入的报文数；文件无法写入时抛异常。
     */
    fun exportPcap(file: File): Int {
        val snapshot = serializePcap()
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { it.write(snapshot.bytes) }
        return snapshot.packets
    }

    private fun serializePcap(): PcapExport {
        val (packets, payloadCount) = synchronized(lock) {
            captured.toList() to captured.count { it.hasPayload }
        }
        val out = ByteArrayOutputStream(24 + packets.sumOf { 16 + it.ip.size })
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0xA1B2C3D4.toInt())
        header.putShort(2)
        header.putShort(4)
        header.putInt(0)
        header.putInt(0)
        header.putInt(65535)
        header.putInt(101) // LINKTYPE_RAW
        out.write(header.array())
        for (packet in packets) {
            val sec = packet.tsMs / 1000
            val usec = (packet.tsMs % 1000) * 1000
            val record = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            record.putInt(sec.toInt())
            record.putInt(usec.toInt())
            record.putInt(packet.ip.size)
            record.putInt(packet.origLen)
            out.write(record.array())
            out.write(packet.ip)
        }
        return PcapExport(out.toByteArray(), packets.size, payloadCount)
    }
}
