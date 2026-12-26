package com.dc.andagent.vpn

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * R145③：VPN 流量分析闭环规则（纯 JVM，无 Android 依赖）。
 *
 * [nextSteps] 确定性输出（顺序即执行顺序），每条都与真实状态绑定；
 * [LIMITS] 为固定局限声明（含不做全量 TCP 中继的边界），供 vpn_diag(summary) 原样返回。
 *
 * 注意：DNS 日志（vpn_diag action=dns/blocked）始终记录域名/结果，不受 payload_capture 影响；
 * payload_capture 只决定 pcap 报文缓冲是否保留完整载荷。VPN 停止后 VpnTelemetry 仍保留
 * 上次会话的 DNS 日志与 pcap 缓冲，而重新 vpn_start（beginSession）会清空它们。
 */
object VpnAnalysisRules {

    fun nextSteps(
        running: Boolean,
        payloadCapture: Boolean,
        dnsQueries: Long,
        capturedPackets: Long,
        privateDns: Boolean,
    ): List<String> {
        val steps = ArrayList<String>()
        val hasEvidence = dnsQueries > 0L || capturedPackets > 0L
        if (!running && !hasEvidence) {
            steps.add("VPN 未运行且本次会话没有抓到数据：先 vpn_start 再让用户复现，DNS 日志会记录域名")
        }
        if (!running && hasEvidence) {
            steps.add("VPN 已停止但保留着上次会话数据（再次 vpn_start 会清空）：先用 vpn_diag(action=dns) 看已有域名、vpn_diag(action=pcap) 导出已有报文，再决定是否重新 vpn_start 抓新流量")
        }
        if (running && !payloadCapture) {
            steps.add("当前 pcap 为元数据模式（只含五元组/长度，不含报文载荷）；DNS 日志/域名照常可用，需要 pcap 里的报文载荷时才 vpn_start(payload_capture=true) 重新抓包")
        }
        if ((running || hasEvidence) && dnsQueries > 0L) {
            steps.add("vpn_diag(action=dns) 看最近域名与结果；vpn_diag(action=blocked) 看被拦截排行；vpn_traffic 看分应用流量排行")
        }
        if (running && dnsQueries == 0L && capturedPackets == 0L) {
            steps.add("尚未抓到 DNS 查询：确认用户已复现、系统 DNS 指向 tun、分流名单未漏掉目标应用")
        }
        if (dnsQueries == 0L && capturedPackets > 0L) {
            steps.add("已抓到报文但还没有 DNS 成功日志：先用 vpn_diag(action=pcap) 导出，把 path 交给 pcap_summary / pcap_dns / pcap_http 解析")
        }
        if (privateDns) {
            steps.add("系统「私人 DNS」已开启，会绕过本 VPN：提示用户在系统设置关闭后复现")
        }
        if (capturedPackets > 0L && payloadCapture) {
            steps.add("vpn_diag(action=pcap) 导出加密 pcap，把返回的 path 直接传给 pcap_summary / pcap_dns / pcap_http 解析（自动解密，无需明文导出）")
        }
        if (capturedPackets > 0L && !payloadCapture) {
            steps.add("vpn_diag(action=pcap) 可导出元数据 pcap（只含五元组/长度，同样能解析 top 会话/端口，但 pcap 内无域名）；想看 pcap 里的 DNS 载荷需 payload_capture=true 重新抓包")
        }
        if (dnsQueries > 0L && capturedPackets == 0L) {
            steps.add("当前没有可导出的 pcap 报文（仅 DNS 日志）：需要包级证据时重新 vpn_start(payload_capture=true) 抓包后再 vpn_diag(action=pcap)")
        }
        steps.add("解读结论必须引用工具返回的域名/字节数/时间点作证据；App 归因只能参考 vpn_traffic 排行与时间窗，不得把 DNS 域名直接说成某个 App 干的")
        return steps
    }

    /**
     * VPN 未运行时的 summary.advice 文案（与 nextSteps 顺序一致）：
     * 已有上次会话证据先分析现有数据（重新 vpn_start 会清空），无证据才提示先开启。
     * running=true 时返回 null（不追加此条）。
     */
    fun stoppedAdvice(running: Boolean, dnsQueries: Long, capturedPackets: Long): String? = when {
        running -> null
        dnsQueries > 0L || capturedPackets > 0L ->
            "VPN 已停止：上次会话的 DNS 日志/抓包仍保留，先用 vpn_diag(action=dns) 看域名、vpn_diag(action=pcap) 导出 pcap；重新 vpn_start 会清空这些数据"
        else -> "VPN 未运行：先调用 vpn_start 才能抓到 DNS 流量"
    }

    /** vpn_diag(summary) 的三个新增顶层字段（payloadCapture / nextSteps / limits），单一事实源。 */
    fun summaryExtrasJson(
        running: Boolean,
        payloadCapture: Boolean,
        dnsQueries: Long,
        capturedPackets: Long,
        privateDns: Boolean,
    ): JsonObject = buildJsonObject {
        put("payloadCapture", payloadCapture)
        putJsonArray("nextSteps") {
            nextSteps(running, payloadCapture, dnsQueries, capturedPackets, privateDns).forEach { add(it) }
        }
        putJsonArray("limits") { LIMITS.forEach { add(it) } }
    }

    val LIMITS: List<String> = listOf(
        "只接管 DNS 网段，不解析 HTTPS 内容",
        "App 内置 DoH/DoT 与系统私人 DNS 会绕过本 VPN",
        "DNS 日志的 client 是 tun 虚拟地址，无法归因到具体 App（App 归因只能参考 vpn_traffic 流量排行与时间窗）",
        "元数据模式下 pcap 只含五元组/长度，不含报文载荷（DNS 日志仍含查询域名）",
        "「被拦截=命中 hosts 规则」，未命中不代表安全",
        "未实现全量 TCP 中继：非 DNS 流量（HTTP/HTTPS 等）不经过本 VPN，hosts 拦截与 pcap 都看不到它们",
    )
}
