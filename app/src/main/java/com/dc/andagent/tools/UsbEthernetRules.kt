package com.dc.andagent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * R163：USB 有线网卡（RNDIS/CDC-ECM/CDC-NCM/CDC-EEM/ASIX/AX88179/RTL8152/RTL8150）
 * 识别与以太网接口命名/速率/排查规则（纯 JVM，不依赖 Android，不抛异常）。
 *
 * 事实依据：
 * - 接口 class/subclass/protocol 规则取自 Linux 上游 drivers/net/usb：
 *   cdc_ether.c / cdc_ncm.c / cdc_eem.c / rndis_host.c。
 * - VID/PID 表取自 asix.c / ax88179_178a.c / r8152.c / rtl8150.c。
 * - gkiBuild 依据 GKI 上游 defconfig（android14-6.1 / 15-6.6 / 16-6.12）：
 *   三分支显式 =m：USB_RTL8152/RTL8150/CDC_EEM/AQC111；Kconfig default y 的
 *   CDCETHER/CDC_NCM/AX8817X 在 USB_USBNET=m 时同样编入；
 *   AX88179_178A 在 14-6.1 无 default，15-6.6/16-6.12 有 default y；
 *   RNDIS_HOST 三分支均无 default，上游默认不含。
 * - r8152 表仅含 android14-6.1 与 android16-6.12 的 Realtek 表项；0x8157/0x815a
 *   仅在 Linux 6.12 之后的主线 r8152 出现，android14-6.1/15-6.6/16-6.12 树中无此表项。
 * - AOSP 系统以太网服务按 config_ethernet_iface_regex 匹配接口：Android 13/14 默认 eth\d，
 *   Android 15+ 默认 (eth|usb)\d+（Connectivity 模块 ServiceConnectivityResources，* 展开），厂商可覆盖。
 */
enum class GkiBuild { ALL, FROM_6_6, NONE }

data class ArgsParse(val action: String, val sampleMs: Int, val error: String?)

data class DriverMatch(
    val key: String,
    val label: String,
    val driver: String,
    val gkiBuild: GkiBuild,
    val matchedBy: String,
)

object UsbEthernetRules {
    private val LIKELY_ETHERNET_REGEX = Regex("^(eth\\d+|usb\\d+|rndis\\d*|en\\w*)$")
    private val SYSTEM_ETH_REGEX = Regex("^eth\\d+$")
    private val AOSP_NEW_ETH_REGEX = Regex("^(eth|usb)\\d+$")
    private val PLACEHOLDER_MAC = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00)

    /** 接口 class/subclass/protocol → 驱动归类；7 条规则见 Linux 上游源码。 */
    fun matchInterface(cls: Int, sub: Int, proto: Int): DriverMatch? = when {
        cls == 0x02 && sub == 0x06 && proto == 0x00 ->
            DriverMatch("cdc_ecm", "CDC ECM", "cdc_ether", GkiBuild.ALL, "interface_class")
        cls == 0x02 && sub == 0x0D && proto == 0x00 ->
            DriverMatch("cdc_ncm", "CDC NCM", "cdc_ncm", GkiBuild.ALL, "interface_class")
        cls == 0x02 && sub == 0x0C && proto == 0x07 ->
            DriverMatch("cdc_eem", "CDC EEM", "cdc_eem", GkiBuild.ALL, "interface_class")
        cls == 0x02 && sub == 0x02 && proto == 0xFF ->
            DriverMatch("rndis", "RNDIS", "rndis_host", GkiBuild.NONE, "interface_class")
        cls == 0xE0 && sub == 0x01 && proto == 0x03 ->
            DriverMatch("rndis_wireless", "RNDIS (wireless)", "rndis_host", GkiBuild.NONE, "interface_class")
        cls == 0xEF && sub == 0x01 && proto == 0x01 ->
            DriverMatch("rndis_activesync", "RNDIS (ActiveSync)", "rndis_host", GkiBuild.NONE, "interface_class")
        cls == 0xEF && sub == 0x04 && proto == 0x01 ->
            DriverMatch("rndis_misc", "RNDIS (misc)", "rndis_host", GkiBuild.NONE, "interface_class")
        else -> null
    }

    /** 厂商私有类（0xFF）网卡的 VID/PID 表；需先于接口 class 匹配。 */
    fun matchVidPid(vendorId: Int, productId: Int): DriverMatch? {
        if (vendorId == 0x0b95) {
            return when (productId) {
                0x1720 -> DriverMatch("asix", "AX88172", "asix", GkiBuild.ALL, "vid_pid")
                0x7720 -> DriverMatch("asix", "AX88772", "asix", GkiBuild.ALL, "vid_pid")
                0x772b -> DriverMatch("asix", "AX88772B", "asix", GkiBuild.ALL, "vid_pid")
                0x772a -> DriverMatch("asix", "AX88772", "asix", GkiBuild.ALL, "vid_pid")
                0x1780 -> DriverMatch("asix", "AX88178", "asix", GkiBuild.ALL, "vid_pid")
                0x7e2b -> DriverMatch("asix", "AX88772B", "asix", GkiBuild.ALL, "vid_pid")
                0x172a -> DriverMatch("asix", "AX88172A", "asix", GkiBuild.ALL, "vid_pid")
                0x1790 -> DriverMatch("ax88179", "AX88179", "ax88179_178a", GkiBuild.FROM_6_6, "vid_pid")
                0x178a -> DriverMatch("ax88179", "AX88178A", "ax88179_178a", GkiBuild.FROM_6_6, "vid_pid")
                else -> null
            }
        }
        if (vendorId == 0x0bda) {
            return when (productId) {
                // 0x8157/0x815a 仅在 Linux 6.12 之后的主线 r8152 出现，
                // android14-6.1/15-6.6/16-6.12 树中无此表项。
                0x8050, 0x8053, 0x8152, 0x8153, 0x8155, 0x8156 ->
                    DriverMatch("rtl8152", "RTL8152 family", "r8152", GkiBuild.ALL, "vid_pid")
                0x8150 -> DriverMatch("rtl8150", "RTL8150", "rtl8150", GkiBuild.ALL, "vid_pid")
                else -> null
            }
        }
        return null
    }

    /** 先按 VID/PID（厂商私有类），再按接口顺序取第一个命中的 class 规则。 */
    fun matchDevice(vendorId: Int, productId: Int, interfaces: List<Triple<Int, Int, Int>>): DriverMatch? {
        matchVidPid(vendorId, productId)?.let { return it }
        for ((cls, sub, proto) in interfaces) {
            matchInterface(cls, sub, proto)?.let { return it }
        }
        return null
    }

    /** 接口名启发式：可能是以太网接口（不代表真实链路或驱动状态）。 */
    fun isLikelyEthernetName(name: String): Boolean =
        LIKELY_ETHERNET_REGEX.matches(name.lowercase(Locale.ROOT))

    /** Android 13/14 AOSP 默认以太网命名规则：eth<数字>（只认小写）。 */
    fun matchesSystemEthRegex(name: String): Boolean =
        SYSTEM_ETH_REGEX.matches(name)

    /** Android 15+ AOSP 默认以太网命名规则：(eth|usb)<数字>（只认小写）。 */
    fun matchesAospNewEthRegex(name: String): Boolean =
        AOSP_NEW_ETH_REGEX.matches(name)

    /** 命名匹配结果：eth（两套默认都命中）、usb（仅 15+ 的 usb\d+ 命中）、none（都不命中）。 */
    fun ethNamingMatch(name: String): String = when {
        matchesSystemEthRegex(name) -> "eth"
        matchesAospNewEthRegex(name) -> "usb"
        else -> "none"
    }

    /** 纯 JVM 参数解析；校验失败返回非 null error，不静默回落。 */
    fun parseArgs(actionRaw: JsonElement?, sampleMsRaw: JsonElement?): ArgsParse {
        var action = "status"
        if (actionRaw != null && actionRaw !is JsonNull) {
            val p = actionRaw as? JsonPrimitive
            if (p == null || !p.isString) {
                return ArgsParse("status", 0, "ERROR: action 需为字符串 status|list")
            }
            val a = p.content.trim().lowercase(Locale.ROOT)
            if (a != "status" && a != "list") {
                return ArgsParse(a, 0, "ERROR: action 仅支持 status|list")
            }
            action = a
        }
        var sampleMs = 0
        if (sampleMsRaw != null && sampleMsRaw !is JsonNull) {
            val p = sampleMsRaw as? JsonPrimitive
            val v = if (p == null || p.isString) null else p.content.toIntOrNull()
            if (v == null) {
                return ArgsParse(action, 0, "ERROR: sample_ms 需为 0 或 500-10000 的整数")
            }
            sampleMs = v
        }
        if (action == "list" && sampleMs != 0) {
            return ArgsParse(action, sampleMs, "ERROR: sample_ms 仅支持 action=status")
        }
        if (sampleMs != 0 && sampleMs !in 500..10000) {
            return ArgsParse(action, sampleMs, "ERROR: sample_ms 需为 0 或 500-10000")
        }
        return ArgsParse(action, sampleMs, null)
    }

    /** 安全遍历迭代器：异常或 null 项立即停止（防死循环），返回已收集项与非 null error（不伪装成正常空/完整列表）。 */
    fun <T> drainSafely(hasMore: () -> Boolean, nextItem: () -> T?): Pair<List<T>, String?> {
        val items = ArrayList<T>()
        while (true) {
            val more = try {
                hasMore()
            } catch (e: Exception) {
                return items to ("hasMoreElements 异常: " + (e.message ?: e.javaClass.simpleName))
            }
            if (!more) break
            val item = try {
                nextItem()
            } catch (e: Exception) {
                return items to ("nextElement 异常: " + (e.message ?: e.javaClass.simpleName))
            } ?: return items to "nextElement 返回 null"
            items.add(item)
        }
        return items to null
    }

    /** 小写 4 位十六进制（取低 16 位）。 */
    fun hex4(v: Int): String = String.format(Locale.ROOT, "%04x", v and 0xFFFF)

    /** 字节数组转小写冒号分隔 MAC；null/空返回 null。 */
    fun formatMac(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return bytes.joinToString(":") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
    }

    /** 归一化 MAC：null/空或占位 02:00:00:00:00:00 返回 null，其余同 formatMac。 */
    fun normalizeMac(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        if (bytes.size == 6 && bytes.contentEquals(PLACEHOLDER_MAC)) return null
        return formatMac(bytes)
    }

    /** 采样速率（字节/秒）；elapsedMs<=0 或 deltaBytes<0 返回 null（不编造数值）。 */
    fun rateBps(deltaBytes: Long, elapsedMs: Long): Double? {
        if (elapsedMs <= 0L || deltaBytes < 0L) return null
        return deltaBytes * 1000.0 / elapsedMs
    }

    val LIMITS: List<String> = listOf(
        "只读：不打开或 claim USB 设备（仅能拿到 UsbManager.deviceList 的接口 class 与 VID/PID，拿不到字符串描述符细节）、不改任何网络配置（Android 无 public API 让第三方 App 配 IP/路由/启用网卡）、不抓包、不落盘。targetSdk<30 时系统可能返回占位 MAC（02:00:00:00:00:00），本工具归一化为 null；hasPermission 查询异常时 permissionGranted 输出 null（不代表未授权）。",
        "是否有驱动取决于厂商内核：GKI 上游 defconfig（android14-6.1 / 15-6.6 / 16-6.12 gki_defconfig）均显式设 USB_RTL8152/USB_RTL8150/USB_NET_CDC_EEM/USB_NET_AQC111=m，且 USB_USBNET=m 时 Kconfig 默认 y 的 USB_NET_CDCETHER/USB_NET_CDC_NCM/USB_NET_AX8817X 同样编入；USB_NET_AX88179_178A 在 android14-6.1 无 default（不编入），在 android15-6.6 与 android16-6.12 有 default y（默认编入）；USB_NET_RNDIS_HOST 三分支均无 default，GKI 上游默认不编入（部分厂商内核自行启用）。表中 gkiBuild 仅依据上游配置，不代表本机内核，vendor 内核可增删驱动，模块还需设备上有对应 .ko。",
        "AOSP 以太网服务按 config_ethernet_iface_regex 匹配接口，Android 13/14 默认 eth\\d，Android 15+ 默认 (eth|usb)\\d+（Connectivity 模块 ServiceConnectivityResources，`*` 展开），厂商可覆盖；本工具只做命名匹配，不代表系统实际是否管理该接口或是否已分配 IP。ethernetNetworks 来源枚举中 allNetworks/getNetworkCapabilities/getLinkProperties 抛异常时输出 networkEnumerationError，此时不据空结果判定未连接。",
        "likelyEthernet/ethNamingMatch 是接口名启发式判断，不代表真实链路或驱动状态；ethernetNetworks 只来自系统 NetworkCapabilities 的 TRANSPORT_ETHERNET；NetworkInterface.getNetworkInterfaces() 在 Android 上对普通 App 可能只列出可见/已关联地址的接口，驱动已加载但未分配 IP 的接口可能不在列表里，不能据此断言接口不存在；该枚举抛异常时输出 interfacesEnumerationError，此时不据接口列表做任何推断。",
        "/sys/class/net/<if>/speed、operstate、carrier 可能因 SELinux 或内核限制读不到，读不到返回 null，不代表接口异常。",
        "TrafficStats 接口收发字节由系统统计，采样速率 = 两次计数差 / 实测窗口（单调时钟）；计数回绕或清零时 delta<0 返回 null，不编造数值；接口级 TrafficStats 计数仅 Android 12（API 31）及以上可读，旧系统返回 null。",
        "不做抓包/端口镜像/内容分析；不分析 VPN 路由与流量归属（以太网网络也可能承载 VPN 流量），接口收发计数不等于去重后的应用流量；本工具不提供有线网卡的抓包能力。",
    )

    /** 确定性排查建议。 */
    fun guide(
        connected: Boolean,
        ethernetIfaces: List<String>,
        candidateIfaces: List<String>,
        candidates: List<DriverMatch>,
        usbEnumerationFailed: Boolean = false,
        networkEnumerationFailed: Boolean = false,
        interfacesEnumerationFailed: Boolean = false,
    ): List<String> {
        if (networkEnumerationFailed) {
            return listOf("网络枚举失败，无法判断当前是否有以太网连接")
        }
        if (connected) {
            if (ethernetIfaces.isEmpty()) {
                return listOf("系统报告存在以太网网络：接口 未知名（系统未给出接口名）")
            }
            return listOf("系统报告存在以太网网络：接口 " + ethernetIfaces.joinToString("、"))
        }
        val out = mutableListOf<String>()
        if (interfacesEnumerationFailed) {
            // 接口列表本身没读到：不能据「列表里未见到 eth 接口」推断驱动未编入，也不做命名警告。
            out.add("网络接口枚举失败，无法判断本机是否存在以太网接口（interfaces 为空不代表没有以太网接口）")
            if (candidates.isNotEmpty()) {
                val seen = LinkedHashSet<String>()
                val labels = candidates.filter { seen.add(it.driver) }
                    .joinToString("、") { "${it.label}（驱动 ${it.driver}）" }
                out.add("已识别到 USB 网卡候选：$labels（接口是否已就绪未知，见 usbEthernetCandidates）")
            } else {
                out.add(
                    if (usbEnumerationFailed) "USB 设备枚举失败，无法判断是否有 USB 网卡"
                    else "未发现 USB 网卡候选：请插入 RNDIS/CDC-ECM/CDC-NCM/ASIX/Realtek 等 USB 网卡（OTG 转接）",
                )
            }
            return out
        }
        val seenDrivers = LinkedHashSet<String>()
        for (c in candidates) {
            if (!seenDrivers.add(c.driver)) continue
            when (c.gkiBuild) {
                GkiBuild.NONE -> out.add(
                    "检测到 USB 网卡 ${c.label}（驱动 ${c.driver}，GKI 上游内核默认未编入）：" +
                        "若接口列表里未见到 eth 接口，通常是内核未编入该驱动，本 App 无法加载内核模块",
                )
                GkiBuild.FROM_6_6 -> out.add(
                    "检测到 USB 网卡 ${c.label}（驱动 ${c.driver}，GKI 上游 android14-6.1 未编入，android15-6.6 起默认编入）：" +
                        "若接口列表里未见到 eth 接口，可能是内核未编入该驱动（取决于内核版本），本 App 无法加载内核模块",
                )
                GkiBuild.ALL -> out.add(
                    "检测到 USB 网卡 ${c.label}（驱动 ${c.driver}，GKI 上游内核默认编入）：" +
                        "请确认 OTG 供电与网线链路，并注意系统以太网服务对接口名的匹配规则（Android 13/14 默认 eth<数字>，Android 15+ 默认 eth<数字> 或 usb<数字>）",
                )
            }
        }
        val usbNamed = candidateIfaces.filter { ethNamingMatch(it) == "usb" }
        if (usbNamed.isNotEmpty()) {
            out.add(
                "接口 " + usbNamed.joinToString("、") +
                    " 匹配 Android 15+ 默认以太网规则 (eth|usb)\\d+，但不匹配 Android 13/14 默认的 eth\\d：在 Android 14 及更早的系统上系统以太网服务默认不会自动管理它",
            )
        }
        val noneNamed = candidateIfaces.filter { ethNamingMatch(it) == "none" }
        if (noneNamed.isNotEmpty()) {
            out.add(
                "接口 " + noneNamed.joinToString("、") +
                    " 不符合 AOSP 默认以太网命名规则（Android 13/14 为 eth\\d，Android 15+ 为 (eth|usb)\\d+；厂商可覆盖）：系统以太网服务可能不会自动管理它",
            )
        }
        if (candidates.isEmpty()) {
            if (usbEnumerationFailed) {
                out.add("USB 设备枚举失败，无法判断是否有 USB 网卡")
            } else {
                out.add("未发现 USB 网卡候选：请插入 RNDIS/CDC-ECM/CDC-NCM/ASIX/Realtek 等 USB 网卡（OTG 转接）")
            }
        }
        return out
    }
}
