package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbEthernetRulesTest {

    /* ------------------------- interface class ------------------------- */

    @Test fun interfaceCdcEcm() {
        val m = UsbEthernetRules.matchInterface(0x02, 0x06, 0x00)
        assertNotNull(m)
        assertEquals("cdc_ecm", m!!.key)
        assertEquals("cdc_ether", m.driver)
        assertEquals(GkiBuild.ALL, m.gkiBuild)
        assertEquals("interface_class", m.matchedBy)
    }

    @Test fun interfaceCdcNcm() {
        val m = UsbEthernetRules.matchInterface(0x02, 0x0D, 0x00)!!
        assertEquals("cdc_ncm", m.key)
        assertEquals("cdc_ncm", m.driver)
        assertEquals(GkiBuild.ALL, m.gkiBuild)
        assertEquals("interface_class", m.matchedBy)
    }

    @Test fun interfaceCdcEem() {
        val m = UsbEthernetRules.matchInterface(0x02, 0x0C, 0x07)!!
        assertEquals("cdc_eem", m.key)
        assertEquals("cdc_eem", m.driver)
        assertEquals(GkiBuild.ALL, m.gkiBuild)
        assertEquals("interface_class", m.matchedBy)
    }

    @Test fun interfaceRndis() {
        val m = UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!
        assertEquals("rndis", m.key)
        assertEquals("rndis_host", m.driver)
        assertEquals(GkiBuild.NONE, m.gkiBuild)
        assertEquals("interface_class", m.matchedBy)
    }

    @Test fun interfaceRndisWireless() {
        val m = UsbEthernetRules.matchInterface(0xE0, 0x01, 0x03)!!
        assertEquals("rndis_wireless", m.key)
        assertEquals("rndis_host", m.driver)
        assertEquals(GkiBuild.NONE, m.gkiBuild)
    }

    @Test fun interfaceRndisActiveSync() {
        val m = UsbEthernetRules.matchInterface(0xEF, 0x01, 0x01)!!
        assertEquals("rndis_activesync", m.key)
        assertEquals("rndis_host", m.driver)
        assertEquals(GkiBuild.NONE, m.gkiBuild)
    }

    @Test fun interfaceRndisMisc() {
        val m = UsbEthernetRules.matchInterface(0xEF, 0x04, 0x01)!!
        assertEquals("rndis_misc", m.key)
        assertEquals("rndis_host", m.driver)
        assertEquals(GkiBuild.NONE, m.gkiBuild)
    }

    @Test fun interfaceNonMatchHid() {
        assertNull(UsbEthernetRules.matchInterface(0x03, 0x01, 0x01))
    }

    @Test fun interfaceNonMatchProtocolMismatch() {
        assertNull(UsbEthernetRules.matchInterface(0x02, 0x06, 0x01))
        assertNull(UsbEthernetRules.matchInterface(0x02, 0x0C, 0x00))
    }

    /* ------------------------------ VID/PID ---------------------------- */

    @Test fun vidPidAsixTable() {
        val cases = mapOf(
            0x1720 to "AX88172",
            0x7720 to "AX88772",
            0x772b to "AX88772B",
            0x772a to "AX88772",
            0x1780 to "AX88178",
            0x7e2b to "AX88772B",
            0x172a to "AX88172A",
        )
        for ((pid, label) in cases) {
            val m = UsbEthernetRules.matchVidPid(0x0b95, pid)
            assertNotNull("pid=$pid", m)
            assertEquals("asix", m!!.key)
            assertEquals("asix", m.driver)
            assertEquals(label, m.label)
            assertEquals(GkiBuild.ALL, m.gkiBuild)
            assertEquals("vid_pid", m.matchedBy)
        }
    }

    @Test fun vidPidAx88772bAndAx88172aExplicit() {
        val m1 = UsbEthernetRules.matchVidPid(0x0b95, 0x7e2b)!!
        assertEquals("AX88772B", m1.label)
        assertEquals("asix", m1.driver)
        assertEquals(GkiBuild.ALL, m1.gkiBuild)
        val m2 = UsbEthernetRules.matchVidPid(0x0b95, 0x172a)!!
        assertEquals("AX88172A", m2.label)
        assertEquals("asix", m2.driver)
        assertEquals(GkiBuild.ALL, m2.gkiBuild)
    }

    @Test fun vidPidAx88179Table() {
        val m1 = UsbEthernetRules.matchVidPid(0x0b95, 0x1790)!!
        assertEquals("ax88179", m1.key)
        assertEquals("AX88179", m1.label)
        assertEquals("ax88179_178a", m1.driver)
        assertEquals(GkiBuild.FROM_6_6, m1.gkiBuild)
        assertEquals("vid_pid", m1.matchedBy)
        val m2 = UsbEthernetRules.matchVidPid(0x0b95, 0x178a)!!
        assertEquals("ax88179", m2.key)
        assertEquals("AX88178A", m2.label)
        assertEquals("ax88179_178a", m2.driver)
        assertEquals(GkiBuild.FROM_6_6, m2.gkiBuild)
    }

    @Test fun vidPidRtl8152FamilyTable() {
        for (pid in listOf(0x8050, 0x8053, 0x8152, 0x8153, 0x8155, 0x8156)) {
            val m = UsbEthernetRules.matchVidPid(0x0bda, pid)
            assertNotNull("pid=$pid", m)
            assertEquals("rtl8152", m!!.key)
            assertEquals("RTL8152 family", m.label)
            assertEquals("r8152", m.driver)
            assertEquals(GkiBuild.ALL, m.gkiBuild)
            assertEquals("vid_pid", m.matchedBy)
        }
    }

    @Test fun vidPidRtl8157And815aNotInAndroidKernelTable() {
        assertNull(UsbEthernetRules.matchVidPid(0x0bda, 0x8157))
        assertNull(UsbEthernetRules.matchVidPid(0x0bda, 0x815a))
    }

    @Test fun vidPidRtl8150() {
        val m = UsbEthernetRules.matchVidPid(0x0bda, 0x8150)!!
        assertEquals("rtl8150", m.key)
        assertEquals("RTL8150", m.label)
        assertEquals("rtl8150", m.driver)
        assertEquals(GkiBuild.ALL, m.gkiBuild)
        assertEquals("vid_pid", m.matchedBy)
    }

    @Test fun vidPidUnknownReturnsNull() {
        assertNull(UsbEthernetRules.matchVidPid(0x1234, 0x5678))
        assertNull(UsbEthernetRules.matchVidPid(0x0b95, 0x9999))
        assertNull(UsbEthernetRules.matchVidPid(0x0bda, 0x9999))
        assertNull(UsbEthernetRules.matchVidPid(0x0000, 0x0000))
    }

    @Test fun gkiBuildFlagsPerDriver() {
        assertEquals(GkiBuild.ALL, UsbEthernetRules.matchInterface(0x02, 0x06, 0x00)!!.gkiBuild)
        assertEquals(GkiBuild.ALL, UsbEthernetRules.matchInterface(0x02, 0x0D, 0x00)!!.gkiBuild)
        assertEquals(GkiBuild.ALL, UsbEthernetRules.matchInterface(0x02, 0x0C, 0x07)!!.gkiBuild)
        assertEquals(GkiBuild.NONE, UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!.gkiBuild)
        assertEquals(GkiBuild.ALL, UsbEthernetRules.matchVidPid(0x0b95, 0x7720)!!.gkiBuild)
        assertEquals(GkiBuild.FROM_6_6, UsbEthernetRules.matchVidPid(0x0b95, 0x1790)!!.gkiBuild)
        assertEquals(GkiBuild.ALL, UsbEthernetRules.matchVidPid(0x0bda, 0x8152)!!.gkiBuild)
        assertEquals(GkiBuild.ALL, UsbEthernetRules.matchVidPid(0x0bda, 0x8150)!!.gkiBuild)
    }

    /* ----------------------------- matchDevice ------------------------- */

    @Test fun matchDevicePrefersVidPidOverInterfaceClass() {
        // AX88179 私有类接口（0xFF）不应被误判为 cdc_ecm，VID/PID 优先。
        val m = UsbEthernetRules.matchDevice(
            0x0b95, 0x1790, listOf(Triple(0xFF, 0xFF, 0x00), Triple(0x02, 0x06, 0x00)),
        )!!
        assertEquals("ax88179", m.key)
        assertEquals("vid_pid", m.matchedBy)
    }

    @Test fun matchDeviceFallsBackToInterfaceClass() {
        val m = UsbEthernetRules.matchDevice(
            0x1234, 0x5678, listOf(Triple(0xFF, 0x00, 0x00), Triple(0x02, 0x0D, 0x00)),
        )!!
        assertEquals("cdc_ncm", m.key)
        assertEquals("interface_class", m.matchedBy)
    }

    @Test fun matchDeviceCompoundTakesFirstMatchingInterface() {
        val m = UsbEthernetRules.matchDevice(
            0x1234, 0x5678,
            listOf(
                Triple(0xFF, 0x00, 0x00),
                Triple(0x02, 0x06, 0x00),
                Triple(0x02, 0x0D, 0x00),
            ),
        )!!
        assertEquals("cdc_ecm", m.key)
        assertEquals("interface_class", m.matchedBy)
    }

    @Test fun matchDeviceNoMatchReturnsNull() {
        assertNull(
            UsbEthernetRules.matchDevice(0x1234, 0x5678, listOf(Triple(0x03, 0x01, 0x01))),
        )
        assertNull(UsbEthernetRules.matchDevice(0x1234, 0x5678, emptyList()))
    }

    /* ----------------------------- name rules -------------------------- */

    @Test fun likelyEthernetNamePositives() {
        for (name in listOf("eth0", "eth12", "usb0", "usb1", "rndis0", "rndis", "enp0s1", "EN0")) {
            assertTrue(name, UsbEthernetRules.isLikelyEthernetName(name))
        }
    }

    @Test fun likelyEthernetNameNegatives() {
        for (name in listOf("lo", "wlan0", "rmnet_data0", "tun0", "p2p-wlan0-0", "dummy0", "ccmni0", "")) {
            assertFalse(name, UsbEthernetRules.isLikelyEthernetName(name))
        }
    }

    @Test fun matchesSystemEthRegexTrue() {
        assertTrue(UsbEthernetRules.matchesSystemEthRegex("eth0"))
        assertTrue(UsbEthernetRules.matchesSystemEthRegex("eth12"))
    }

    @Test fun matchesSystemEthRegexFalse() {
        for (name in listOf("usb0", "eth", "eth0x", "Eth0", "ETH0", "eth-0", "eth0 ")) {
            assertFalse(name, UsbEthernetRules.matchesSystemEthRegex(name))
        }
    }

    @Test fun matchesAospNewEthRegexTrue() {
        for (name in listOf("eth0", "eth12", "usb0", "usb12")) {
            assertTrue(name, UsbEthernetRules.matchesAospNewEthRegex(name))
        }
    }

    @Test fun matchesAospNewEthRegexFalse() {
        for (name in listOf("rndis0", "eth", "usb", "Eth0", "USB0", "usb0x", "usb-0", "usb0 ")) {
            assertFalse(name, UsbEthernetRules.matchesAospNewEthRegex(name))
        }
    }

    @Test fun ethNamingMatchThreeValues() {
        assertEquals("eth", UsbEthernetRules.ethNamingMatch("eth0"))
        assertEquals("eth", UsbEthernetRules.ethNamingMatch("eth12"))
        assertEquals("usb", UsbEthernetRules.ethNamingMatch("usb0"))
        assertEquals("usb", UsbEthernetRules.ethNamingMatch("usb12"))
        assertEquals("none", UsbEthernetRules.ethNamingMatch("rndis0"))
        assertEquals("none", UsbEthernetRules.ethNamingMatch("wlan0"))
        assertEquals("none", UsbEthernetRules.ethNamingMatch("Eth0"))
    }

    /* ------------------------------ formatting ------------------------- */

    @Test fun hex4FormatsLowercaseFourDigits() {
        assertEquals("0b95", UsbEthernetRules.hex4(0x0b95))
        assertEquals("0000", UsbEthernetRules.hex4(0))
        assertEquals("ffff", UsbEthernetRules.hex4(0x1ffff))
        assertEquals("8152", UsbEthernetRules.hex4(0x8152))
    }

    @Test fun formatMacNormalAndEdgeCases() {
        val mac = byteArrayOf(0x02, 0x1A, 0x2B, 0x3C, 0x4D, 0x5E)
        assertEquals("02:1a:2b:3c:4d:5e", UsbEthernetRules.formatMac(mac))
        assertEquals("00:ff", UsbEthernetRules.formatMac(byteArrayOf(0x00, 0xFF.toByte())))
    }

    @Test fun formatMacNullAndEmpty() {
        assertNull(UsbEthernetRules.formatMac(null))
        assertNull(UsbEthernetRules.formatMac(ByteArray(0)))
    }

    @Test fun normalizeMacRejectsPlaceholderAndNull() {
        assertNull(UsbEthernetRules.normalizeMac(null))
        assertNull(UsbEthernetRules.normalizeMac(ByteArray(0)))
        assertNull(UsbEthernetRules.normalizeMac(byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00)))
        assertEquals(
            "02:00:00:00:00:00:01",
            UsbEthernetRules.normalizeMac(byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01)),
        )
        assertEquals(
            "02:1a:2b:3c:4d:5e",
            UsbEthernetRules.normalizeMac(byteArrayOf(0x02, 0x1A, 0x2B, 0x3C, 0x4D, 0x5E)),
        )
        // 全 0 六字节不是占位值（占位首字节为 0x02），按正常地址输出。
        assertEquals(
            "00:00:00:00:00:00",
            UsbEthernetRules.normalizeMac(ByteArray(6)),
        )
    }

    @Test fun rateBpsNormalAndEdgeCases() {
        assertEquals(500.0, UsbEthernetRules.rateBps(1000, 2000)!!, 1e-9)
        assertEquals(0.0, UsbEthernetRules.rateBps(0, 1000)!!, 1e-9)
        assertNull(UsbEthernetRules.rateBps(-1, 1000))
        assertNull(UsbEthernetRules.rateBps(1000, 0))
        assertNull(UsbEthernetRules.rateBps(1000, -5))
    }

    @Test fun rateBpsZeroElapsedAndNegativeDeltaReturnNull() {
        assertNull(UsbEthernetRules.rateBps(0, 0))
        assertNull(UsbEthernetRules.rateBps(Long.MIN_VALUE, 10))
        assertEquals(123.0, UsbEthernetRules.rateBps(123, 1000)!!, 1e-9)
    }

    /* -------------------------------- LIMITS --------------------------- */

    @Test fun limitsHasSevenHonestBoundaries() {
        assertEquals(7, UsbEthernetRules.LIMITS.size)
        val joined = UsbEthernetRules.LIMITS.joinToString("\n")
        assertTrue(joined.contains("只读"))
        assertTrue(joined.contains("GKI"))
        assertTrue(joined.contains("android14-6.1"))
        assertTrue(joined.contains("android15-6.6"))
        assertTrue(joined.contains("android16-6.12"))
        assertTrue(joined.contains("AX88179_178A"))
        assertTrue(joined.contains("RNDIS_HOST"))
        assertTrue(joined.contains(".ko"))
        assertTrue(joined.contains("eth\\d"))
        assertTrue(joined.contains("TrafficStats"))
        assertTrue(joined.contains("不抓包"))
        assertTrue(joined.contains("占位 MAC"))
        assertTrue(joined.contains("ServiceConnectivityResources"))
        assertTrue(joined.contains("Android 15+"))
        assertTrue(joined.contains("API 31"))
        assertTrue(joined.contains("getNetworkInterfaces"))
        assertTrue(joined.contains("interfacesEnumerationError"))
        assertTrue(joined.contains("networkEnumerationError"))
        assertTrue(joined.contains("getNetworkCapabilities"))
        assertTrue(joined.contains("VPN"))
    }

    /* ------------------------------ parseArgs -------------------------- */

    @Test fun parseArgsActionDefaultsAndNormalization() {
        val missing = UsbEthernetRules.parseArgs(null, null)
        assertEquals("status", missing.action)
        assertEquals(0, missing.sampleMs)
        assertNull(missing.error)

        val jsonNull = UsbEthernetRules.parseArgs(JsonNull, JsonNull)
        assertEquals("status", jsonNull.action)
        assertEquals(0, jsonNull.sampleMs)
        assertNull(jsonNull.error)

        val normal = UsbEthernetRules.parseArgs(JsonPrimitive("status"), JsonNull)
        assertEquals("status", normal.action)
        assertNull(normal.error)

        val list = UsbEthernetRules.parseArgs(JsonPrimitive("list"), null)
        assertEquals("list", list.action)
        assertNull(list.error)

        val upper = UsbEthernetRules.parseArgs(JsonPrimitive("LIST"), null)
        assertEquals("list", upper.action)
        assertNull(upper.error)

        val spaced = UsbEthernetRules.parseArgs(JsonPrimitive("  Status  "), null)
        assertEquals("status", spaced.action)
        assertNull(spaced.error)
    }

    @Test fun parseArgsActionErrors() {
        val unknown = UsbEthernetRules.parseArgs(JsonPrimitive("foo"), null)
        assertEquals("ERROR: action 仅支持 status|list", unknown.error)

        val number = UsbEthernetRules.parseArgs(JsonPrimitive(1), null)
        assertEquals("ERROR: action 需为字符串 status|list", number.error)

        val array = UsbEthernetRules.parseArgs(JsonArray(emptyList()), null)
        assertEquals("ERROR: action 需为字符串 status|list", array.error)

        val obj = UsbEthernetRules.parseArgs(buildJsonObject {}, null)
        assertEquals("ERROR: action 需为字符串 status|list", obj.error)
    }

    @Test fun parseArgsSampleMsValidAndInvalid() {
        val missing = UsbEthernetRules.parseArgs(JsonPrimitive("status"), null)
        assertNull(missing.error)
        assertEquals(0, missing.sampleMs)

        val zero = UsbEthernetRules.parseArgs(JsonPrimitive("status"), JsonPrimitive(0))
        assertNull(zero.error)
        assertEquals(0, zero.sampleMs)

        val low = UsbEthernetRules.parseArgs(JsonPrimitive("status"), JsonPrimitive(500))
        assertNull(low.error)
        assertEquals(500, low.sampleMs)

        val high = UsbEthernetRules.parseArgs(JsonPrimitive("status"), JsonPrimitive(10000))
        assertNull(high.error)
        assertEquals(10000, high.sampleMs)

        val jsonNull = UsbEthernetRules.parseArgs(JsonPrimitive("status"), JsonNull)
        assertNull(jsonNull.error)
        assertEquals(0, jsonNull.sampleMs)

        val badValues = listOf(
            JsonPrimitive(499),
            JsonPrimitive(10001),
            JsonPrimitive(-1),
            JsonPrimitive(500.5),
            JsonPrimitive(true),
            JsonPrimitive("500"),
            JsonPrimitive(2147483648L),
            JsonArray(emptyList()),
            buildJsonObject {},
        )
        for (bad in badValues) {
            val r = UsbEthernetRules.parseArgs(JsonPrimitive("status"), bad)
            assertNotNull("input=$bad", r.error)
            assertTrue("input=$bad", r.error == "ERROR: sample_ms 需为 0 或 500-10000 的整数" || r.error == "ERROR: sample_ms 需为 0 或 500-10000")
        }

        val listWithSample = UsbEthernetRules.parseArgs(JsonPrimitive("list"), JsonPrimitive(500))
        assertEquals("ERROR: sample_ms 仅支持 action=status", listWithSample.error)
    }

    /* -------------------------------- guide ---------------------------- */

    @Test fun guideConnectedWithEthernetInterface() {
        val out = UsbEthernetRules.guide(
            connected = true,
            ethernetIfaces = listOf("eth0", "eth1"),
            candidateIfaces = listOf("eth0"),
            candidates = listOf(UsbEthernetRules.matchVidPid(0x0bda, 0x8152)!!),
        )
        assertEquals(listOf("系统报告存在以太网网络：接口 eth0、eth1"), out)
    }

    @Test fun guideConnectedWithoutInterfaceNameStillReportsConnected() {
        val out = UsbEthernetRules.guide(
            connected = true,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = emptyList(),
        )
        assertEquals(listOf("系统报告存在以太网网络：接口 未知名（系统未给出接口名）"), out)
    }

    @Test fun guideNetworkEnumerationFailed() {
        val out = UsbEthernetRules.guide(
            connected = true,
            ethernetIfaces = listOf("eth0"),
            candidateIfaces = listOf("eth0"),
            candidates = listOf(UsbEthernetRules.matchVidPid(0x0bda, 0x8152)!!),
            networkEnumerationFailed = true,
        )
        assertEquals(listOf("网络枚举失败，无法判断当前是否有以太网连接"), out)
    }

    @Test fun guideUsbEnumerationFailed() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = emptyList(),
            usbEnumerationFailed = true,
        )
        assertEquals(listOf("USB 设备枚举失败，无法判断是否有 USB 网卡"), out)
    }

    @Test fun guideInterfacesEnumerationFailedSuppressesInterfaceInference() {
        // 接口枚举失败时不得据「列表里未见到 eth 接口」推断驱动未编入，也不做命名警告；
        // 候选仍以「已识别」陈述（不推断驱动状态/接口是否就绪）。
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = listOf(UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!),
            interfacesEnumerationFailed = true,
        )
        assertEquals(
            listOf(
                "网络接口枚举失败，无法判断本机是否存在以太网接口（interfaces 为空不代表没有以太网接口）",
                "已识别到 USB 网卡候选：RNDIS（驱动 rndis_host）（接口是否已就绪未知，见 usbEthernetCandidates）",
            ),
            out,
        )
    }

    @Test fun guideInterfacesEnumerationFailedDeduplicatesCandidateDrivers() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = listOf(
                UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!,
                UsbEthernetRules.matchInterface(0xE0, 0x01, 0x03)!!,
                UsbEthernetRules.matchVidPid(0x0bda, 0x8152)!!,
            ),
            interfacesEnumerationFailed = true,
        )
        assertEquals(2, out.size)
        assertEquals(
            "已识别到 USB 网卡候选：RNDIS（驱动 rndis_host）、RTL8152 family（驱动 r8152）（接口是否已就绪未知，见 usbEthernetCandidates）",
            out[1],
        )
    }

    @Test fun guideInterfacesEnumerationFailedStillReportsUsbEnumerationFailure() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = emptyList(),
            usbEnumerationFailed = true,
            interfacesEnumerationFailed = true,
        )
        assertEquals(
            listOf(
                "网络接口枚举失败，无法判断本机是否存在以太网接口（interfaces 为空不代表没有以太网接口）",
                "USB 设备枚举失败，无法判断是否有 USB 网卡",
            ),
            out,
        )
    }

    @Test fun guideInterfacesEnumerationFailedKeepsConnectedMessage() {
        val out = UsbEthernetRules.guide(
            connected = true,
            ethernetIfaces = listOf("eth0"),
            candidateIfaces = emptyList(),
            candidates = emptyList(),
            interfacesEnumerationFailed = true,
        )
        assertEquals(listOf("系统报告存在以太网网络：接口 eth0"), out)
    }

    @Test fun guideNotConnectedWithNotCompiledDriver() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = listOf(UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!),
        )
        assertEquals(1, out.size)
        assertEquals(
            "检测到 USB 网卡 RNDIS（驱动 rndis_host，GKI 上游内核默认未编入）：" +
                "若接口列表里未见到 eth 接口，通常是内核未编入该驱动，本 App 无法加载内核模块",
            out[0],
        )
    }

    @Test fun guideFrom66DriverMentionsAndroidVersionDifference() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = listOf(UsbEthernetRules.matchVidPid(0x0b95, 0x1790)!!),
        )
        assertEquals(1, out.size)
        assertEquals(
            "检测到 USB 网卡 AX88179（驱动 ax88179_178a，GKI 上游 android14-6.1 未编入，android15-6.6 起默认编入）：" +
                "若接口列表里未见到 eth 接口，可能是内核未编入该驱动（取决于内核版本），本 App 无法加载内核模块",
            out[0],
        )
    }

    @Test fun guideCompiledDriverMentionsOtgAndEthNaming() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = listOf(UsbEthernetRules.matchVidPid(0x0bda, 0x8152)!!),
        )
        assertEquals(1, out.size)
        assertEquals(
            "检测到 USB 网卡 RTL8152 family（驱动 r8152，GKI 上游内核默认编入）：" +
                "请确认 OTG 供电与网线链路，并注意系统以太网服务对接口名的匹配规则（Android 13/14 默认 eth<数字>，Android 15+ 默认 eth<数字> 或 usb<数字>）",
            out[0],
        )
    }

    @Test fun guideDeduplicatesCandidatesByDriver() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = listOf(
                UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!,
                UsbEthernetRules.matchInterface(0xE0, 0x01, 0x03)!!,
                UsbEthernetRules.matchVidPid(0x0b95, 0x7720)!!,
            ),
        )
        // 两个 rndis_host 候选只保留第一条，再保留 asix 一条。
        assertEquals(2, out.size)
        assertTrue(out[0].contains("rndis_host"))
        assertTrue(out[1].contains("驱动 asix"))
    }

    @Test fun guideWarnsUsbAndNoneNamedInterfaces() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = listOf("eth0", "usb0", "usb1", "rndis0"),
            candidates = listOf(UsbEthernetRules.matchInterface(0x02, 0x02, 0xFF)!!),
        )
        assertEquals(3, out.size)
        assertEquals(
            "接口 usb0、usb1 匹配 Android 15+ 默认以太网规则 (eth|usb)\\d+，但不匹配 Android 13/14 默认的 eth\\d：在 Android 14 及更早的系统上系统以太网服务默认不会自动管理它",
            out[1],
        )
        assertEquals(
            "接口 rndis0 不符合 AOSP 默认以太网命名规则（Android 13/14 为 eth\\d，Android 15+ 为 (eth|usb)\\d+；厂商可覆盖）：系统以太网服务可能不会自动管理它",
            out[2],
        )
    }

    @Test fun guideNoCandidatesWhenListEmpty() {
        val out = UsbEthernetRules.guide(
            connected = false,
            ethernetIfaces = emptyList(),
            candidateIfaces = emptyList(),
            candidates = emptyList(),
        )
        assertEquals(
            listOf("未发现 USB 网卡候选：请插入 RNDIS/CDC-ECM/CDC-NCM/ASIX/Realtek 等 USB 网卡（OTG 转接）"),
            out,
        )
    }

    /* ---------------------------- drainSafely -------------------------- */

    @Test fun drainSafelyCollectsAllItems() {
        val items = listOf("a", "b", "c")
        var i = 0
        val (out, err) = UsbEthernetRules.drainSafely({ i < items.size }, { items[i++] })
        assertEquals(items, out)
        assertNull(err)
    }

    @Test fun drainSafelyReportsHasNextExceptionBeforeAnyItem() {
        val (out, err) = UsbEthernetRules.drainSafely<String>({ throw IllegalStateException("boom-has") }, { "x" })
        assertTrue(out.isEmpty())
        assertEquals("hasMoreElements 异常: boom-has", err)
    }

    @Test fun drainSafelyKeepsPartialItemsAndReportsNextException() {
        // 第一项成功、第二项抛异常：保留已收集项，但必须返回非 null error（不伪装成完整列表）。
        var calls = 0
        val (out, err) = UsbEthernetRules.drainSafely(
            hasMore = { true },
            nextItem = {
                calls++
                if (calls == 1) "first" else throw RuntimeException("boom-next")
            },
        )
        assertEquals(listOf("first"), out)
        assertEquals("nextElement 异常: boom-next", err)
    }

    @Test fun drainSafelyReportsNullItemWithoutMessageFallback() {
        val (out, err) = UsbEthernetRules.drainSafely<String>({ true }, { throw RuntimeException() })
        assertTrue(out.isEmpty())
        assertTrue(err!!.startsWith("nextElement 异常: "))
        assertTrue(err.contains("RuntimeException"))

        val (out2, err2) = UsbEthernetRules.drainSafely<String>({ true }, { null })
        assertTrue(out2.isEmpty())
        assertEquals("nextElement 返回 null", err2)
    }
}
