package com.dc.andagent.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** R145③：VPN 流量分析闭环规则（纯 JVM）。 */
class VpnAnalysisRulesTest {

    @Test
    fun notRunningWithoutDataSuggestsStartingAndReproducing() {
        val steps = VpnAnalysisRules.nextSteps(
            running = false, payloadCapture = false, dnsQueries = 0, capturedPackets = 0, privateDns = false,
        )
        assertEquals(2, steps.size)
        assertTrue(steps[0].contains("VPN 未运行"))
        assertTrue(steps[0].contains("vpn_start"))
        assertTrue(steps[0].contains("DNS 日志会记录域名"))
        assertFalse(steps.any { it.contains("元数据模式") })
        assertFalse(steps.any { it.contains("tun") })
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun stoppedWithEvidenceAnalyzesExistingDataBeforeRestart() {
        val steps = VpnAnalysisRules.nextSteps(
            running = false, payloadCapture = true, dnsQueries = 5, capturedPackets = 3, privateDns = false,
        )
        assertTrue(steps[0].contains("VPN 已停止"))
        assertTrue(steps[0].contains("清空"))
        assertTrue(steps[0].contains("vpn_diag(action=dns)"))
        assertTrue(steps[0].contains("vpn_diag(action=pcap)"))
        // 先分析现有证据，再谈重新抓包
        val first = steps[0]
        assertTrue(first.indexOf("先用") >= 0)
        assertTrue(first.indexOf("先用") < first.indexOf("再决定是否重新 vpn_start"))
        assertFalse("停止且已有证据时不得声称尚未抓到", steps.any { it.contains("尚未抓到 DNS 查询") })
        assertTrue(steps.any { it.contains("vpn_diag(action=dns)") && it.contains("vpn_traffic") })
        assertTrue(steps.any { it.contains("自动解密") })
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun stoppedMetadataEvidenceStillSuggestsMetadataPcapAndDnsLog() {
        val steps = VpnAnalysisRules.nextSteps(
            running = false, payloadCapture = false, dnsQueries = 5, capturedPackets = 3, privateDns = false,
        )
        assertTrue(steps[0].contains("VPN 已停止"))
        assertTrue(steps.any { it.contains("vpn_diag(action=dns)") && it.contains("vpn_traffic") })
        assertTrue(steps.any { it.contains("元数据 pcap") && it.contains("pcap 内无域名") })
        assertFalse(steps.any { it.contains("尚未抓到 DNS 查询") })
        assertFalse(steps.any { it.contains("当前 pcap 为元数据模式") })
    }

    @Test
    fun runningWithoutPayloadCaptureKeepsDnsLogsUsableAndWarnsPcapMetadata() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = false, dnsQueries = 0, capturedPackets = 0, privateDns = false,
        )
        assertEquals(3, steps.size)
        assertTrue(steps[0].contains("元数据模式"))
        assertTrue(steps[0].contains("DNS 日志/域名照常可用"))
        assertTrue(steps[0].contains("vpn_start(payload_capture=true)"))
        assertTrue(steps[1].contains("尚未抓到 DNS 查询"))
        assertTrue(steps.last().contains("App 归因"))
    }

    @Test
    fun metadataModeWithDnsQueriesStillPointsToDnsLogAndTraffic() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = false, dnsQueries = 4, capturedPackets = 2, privateDns = false,
        )
        assertTrue(steps[0].contains("元数据模式"))
        assertTrue(steps.any { it.contains("vpn_diag(action=dns)") && it.contains("vpn_diag(action=blocked)") })
        assertTrue(steps.any { it.contains("vpn_traffic") })
        assertTrue(steps.any { it.contains("元数据 pcap") })
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun payloadCaptureWithZeroDnsSuggestsReproduceAndCheckTun() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = true, dnsQueries = 0, capturedPackets = 0, privateDns = false,
        )
        assertEquals(2, steps.size)
        assertTrue(steps[0].contains("尚未抓到 DNS 查询"))
        assertTrue(steps[0].contains("tun"))
        assertFalse(steps.any { it.contains("vpn_diag(action=dns)") })
    }

    @Test
    fun payloadCaptureWithDnsOnlyMentionsPcapGap() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = true, dnsQueries = 5, capturedPackets = 0, privateDns = false,
        )
        assertEquals(3, steps.size)
        assertTrue(steps[0].contains("vpn_diag(action=dns)"))
        assertTrue(steps[0].contains("vpn_diag(action=blocked)"))
        assertTrue(steps[0].contains("vpn_traffic"))
        assertTrue(steps[1].contains("没有可导出的 pcap 报文"))
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun privateDnsAddsWarningStep() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = true, dnsQueries = 3, capturedPackets = 3, privateDns = true,
        )
        assertEquals(4, steps.size)
        assertTrue(steps[0].contains("vpn_diag(action=dns)"))
        assertTrue(steps[1].contains("私人 DNS"))
        assertTrue(steps[2].contains("vpn_diag(action=pcap)"))
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun capturedPacketsWithoutDnsLogsSuggestParsingPcap() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = true, dnsQueries = 0, capturedPackets = 3, privateDns = false,
        )
        assertEquals(3, steps.size)
        assertTrue(steps[0].contains("没有 DNS 成功日志"))
        assertTrue(steps[0].contains("pcap_summary"))
        assertTrue(steps[1].contains("自动解密"))
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun capturedPacketsWithoutPayloadSuggestsMetadataPcap() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = false, dnsQueries = 0, capturedPackets = 3, privateDns = false,
        )
        assertEquals(4, steps.size)
        assertTrue(steps[0].contains("元数据模式"))
        assertTrue(steps[1].contains("没有 DNS 成功日志"))
        assertTrue(steps[2].contains("元数据 pcap"))
        assertTrue(steps[2].contains("payload_capture=true"))
        assertFalse(steps.any { it.contains("自动解密") })
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun capturedPacketsWithPayloadSuggestsEncryptedPcapLoop() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = true, dnsQueries = 3, capturedPackets = 3, privateDns = false,
        )
        assertEquals(3, steps.size)
        assertTrue(steps[0].contains("vpn_diag(action=dns)"))
        assertTrue(steps[1].contains("vpn_diag(action=pcap)"))
        assertTrue(steps[1].contains("pcap_summary"))
        assertTrue(steps[1].contains("pcap_dns"))
        assertTrue(steps[1].contains("pcap_http"))
        assertTrue(steps[1].contains("自动解密"))
        assertTrue(steps.last().contains("证据"))
    }

    @Test
    fun fullOrderIsDeterministic() {
        val steps = VpnAnalysisRules.nextSteps(
            running = true, payloadCapture = true, dnsQueries = 3, capturedPackets = 3, privateDns = true,
        )
        assertEquals(4, steps.size)
        assertTrue(steps[0].contains("vpn_diag(action=dns)"))
        assertTrue(steps[1].contains("私人 DNS"))
        assertTrue(steps[2].contains("vpn_diag(action=pcap)"))
        assertTrue(steps[3].contains("证据"))
    }

    @Test
    fun limitsStateHonestBoundaries() {
        assertTrue("LIMITS 应含 DoH 限定", VpnAnalysisRules.LIMITS.any { it.contains("DoH") })
        assertTrue("LIMITS 应含无法归因限定", VpnAnalysisRules.LIMITS.any { it.contains("无法归因") })
        assertTrue("LIMITS 应含元数据限定", VpnAnalysisRules.LIMITS.any { it.contains("元数据") })
        assertTrue(
            "LIMITS 不得声称元数据模式没有域名日志",
            VpnAnalysisRules.LIMITS.none { it.contains("默认元数据模式不含域名载荷") },
        )
        assertTrue(
            "LIMITS 应含不做全量 TCP 中继边界",
            VpnAnalysisRules.LIMITS.any {
                it.contains("未实现全量 TCP 中继") && it.contains("非 DNS") && it.contains("不经过本 VPN")
            },
        )
        assertTrue(VpnAnalysisRules.LIMITS.size <= 6)
    }

    @Test
    fun stoppedAdviceMatchesNextStepsOrder() {
        // 未运行且零证据：提示先开启
        val cold = VpnAnalysisRules.stoppedAdvice(running = false, dnsQueries = 0, capturedPackets = 0)
        assertTrue(cold!!.contains("先调用 vpn_start"))
        // 未运行但已有证据：先分析现有数据，且明确重新 vpn_start 会清空
        val warm = VpnAnalysisRules.stoppedAdvice(running = false, dnsQueries = 5, capturedPackets = 0)
        assertTrue(warm!!.contains("已停止"))
        assertTrue(warm.contains("清空"))
        assertFalse(warm.contains("先调用 vpn_start"))
        val warmPackets = VpnAnalysisRules.stoppedAdvice(running = false, dnsQueries = 0, capturedPackets = 2)
        assertTrue(warmPackets!!.contains("已停止"))
        // 运行中不追加此条
        assertNull(VpnAnalysisRules.stoppedAdvice(running = true, dnsQueries = 3, capturedPackets = 3))
    }

    @Test
    fun summaryExtrasJsonEmitsPayloadCaptureNextStepsAndLimits() {
        val extras = VpnAnalysisRules.summaryExtrasJson(
            running = true, payloadCapture = true, dnsQueries = 3, capturedPackets = 3, privateDns = false,
        )
        val obj = Json.parseToJsonElement(extras.toString()).jsonObject
        assertEquals(
            setOf("payloadCapture", "nextSteps", "limits"),
            obj.keys,
        )
        assertEquals(true, obj["payloadCapture"]!!.jsonPrimitive.boolean)
        assertEquals(VpnAnalysisRules.nextSteps(true, true, 3, 3, false).size, obj["nextSteps"]!!.jsonArray.size)
        assertEquals(VpnAnalysisRules.LIMITS.size, obj["limits"]!!.jsonArray.size)
        assertTrue(
            "summaryExtrasJson limits 应含不做全量 TCP 中继边界",
            obj["limits"]!!.jsonArray.any {
                val text = it.jsonPrimitive.content
                text.contains("未实现全量 TCP 中继") && text.contains("非 DNS") && text.contains("不经过本 VPN")
            },
        )

        val off = VpnAnalysisRules.summaryExtrasJson(
            running = false, payloadCapture = false, dnsQueries = 0, capturedPackets = 0, privateDns = false,
        )
        val offObj = Json.parseToJsonElement(off.toString()).jsonObject
        assertEquals(false, offObj["payloadCapture"]!!.jsonPrimitive.boolean)
        assertTrue(offObj["nextSteps"]!!.jsonArray.size >= 1)
    }

    @Test
    fun nextStepsNeverRequirePlaintextExport() {
        val all = listOf(
            VpnAnalysisRules.nextSteps(false, false, 0, 0, false),
            VpnAnalysisRules.nextSteps(false, true, 5, 3, false),
            VpnAnalysisRules.nextSteps(true, false, 0, 0, false),
            VpnAnalysisRules.nextSteps(true, true, 0, 0, false),
            VpnAnalysisRules.nextSteps(true, true, 3, 3, true),
            VpnAnalysisRules.nextSteps(true, false, 0, 3, false),
        ).flatten()
        assertFalse("不得要求必须导出明文", all.any { it.contains("必须导出明文") })
        assertTrue(all.any { it.contains("无需明文导出") })
    }
}
