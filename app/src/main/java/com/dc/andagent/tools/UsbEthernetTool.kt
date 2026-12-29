package com.dc.andagent.tools

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * R163：USB 有线网卡与以太网连接只读观测工具。
 *
 * 只读：仅读取 UsbManager.deviceList / ConnectivityManager / NetworkInterface / TrafficStats /
 * sysfs 文本，不打开或 claim USB 设备、不发送控制传输、不改任何网络配置、不抓包、不落盘。
 */
class UsbEthernetTool(private val context: Context) : Tool {
    override val name = "usb_ethernet"
    override val description = "观测 USB 有线网卡与以太网连接（只读）：action=status（默认）返回系统以太网网络（Transport=Ethernet：接口名/IPv4/IPv6/DNS/域名/MTU/系统估算上下行带宽/是否计费/是否 VPN/DHCP 服务器）、应用可见的网络接口摘要（MAC/MTU/地址/是否疑似以太网/命名是否匹配 AOSP 以太网默认接口名（Android 13/14 eth<数字>，Android 15+ eth<数字> 或 usb<数字>）/sysfs 链路速率与状态/TrafficStats 收发字节）、已插 USB 设备中的网卡候选（按接口 class/subclass/protocol 与 VID/PID 归类 cdc_ecm/cdc_ncm/cdc_eem/rndis/asix/ax88179/rtl8152/rtl8150，同一设备多个接口命中时只取首个；并标注 GKI 上游内核默认编入情况（统一编入 / 仅 android15-6.6 起编入 / 默认未编入））与排查建议 guide；action=list 列出全部 USB 设备与应用可见的网络接口（含非以太网）；sample_ms>0 时在窗口内采样以太网接口的收发速率（字节/秒）。只读：不打开/claim USB 设备、不改任何网络配置、不抓包/不做路由、不落盘。"
    override val parameters = schemaOf(
        "action" to strParam("status（默认）当前以太网连接与 USB 网卡候选 | list 全部 USB 设备与应用可见的网络接口"),
        "sample_ms" to intParam("status 可选：采样窗口毫秒，默认 0 不采样；>0 时范围 500-10000，要求当前存在以太网接口，返回该接口窗口内 rx/tx 速率"),
    )

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        try {
            executeInner(args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private data class IfaceInfo(
        val index: Int,
        val cls: Int,
        val sub: Int,
        val proto: Int,
    )

    private data class UsbDevInfo(
        val deviceId: Int,
        val vendorId: Int,
        val productId: Int,
        val interfaces: List<IfaceInfo>,
        val match: DriverMatch?,
        val permissionGranted: Boolean?,
    )

    private data class EthNetInfo(
        val interfaceName: String?,
        val vpn: Boolean,
        val json: JsonObject,
    )

    private data class IfaceSummary(
        val name: String,
        val likelyEthernet: Boolean,
        val ethNamingMatch: String,
        val json: JsonObject,
    )

    private suspend fun executeInner(args: JsonObject): String {
        val parsed = UsbEthernetRules.parseArgs(args["action"], args["sample_ms"])
        if (parsed.error != null) return parsed.error
        val action = parsed.action
        val sampleMs = parsed.sampleMs
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val (usbInfos, usbError) = collectUsbDevices(usbManager)
        return when (action) {
            "status" -> statusAction(cm, usbInfos, usbError, sampleMs)
            else -> listAction(usbInfos, usbError)
        }
    }

    /* ------------------------------- USB -------------------------------- */

    private fun collectUsbDevices(manager: UsbManager?): Pair<List<UsbDevInfo>, String?> {
        if (manager == null) return emptyList<UsbDevInfo>() to "UsbManager 不可用"
        val result = runCatching { manager.deviceList.values.toList() }
        val devices = result.getOrNull()
            ?: return emptyList<UsbDevInfo>() to ("deviceList 异常: " + (result.exceptionOrNull()?.message ?: "未知错误"))
        val mapped = devices.map { device ->
            val ifaces = ArrayList<IfaceInfo>()
            val count = runCatching { device.interfaceCount }.getOrDefault(0)
            for (i in 0 until count) {
                // 假设条款：无权限或异常时 getInterface 可能抛异常，runCatching 包住并跳过，如实返回已读到的接口。
                val iface = runCatching { device.getInterface(i) }.getOrNull() ?: continue
                ifaces.add(
                    IfaceInfo(
                        index = i,
                        cls = iface.interfaceClass,
                        sub = iface.interfaceSubclass,
                        proto = iface.interfaceProtocol,
                    ),
                )
            }
            val match = UsbEthernetRules.matchDevice(
                device.vendorId,
                device.productId,
                ifaces.map { Triple(it.cls, it.sub, it.proto) },
            )
            // 假设条款：hasPermission 查询异常时如实输出 null（不代表未授权）。
            val granted = runCatching { manager?.hasPermission(device) }.getOrNull()
            UsbDevInfo(
                deviceId = runCatching { device.deviceId }.getOrDefault(0),
                vendorId = runCatching { device.vendorId }.getOrDefault(0),
                productId = runCatching { device.productId }.getOrDefault(0),
                interfaces = ifaces,
                match = match,
                permissionGranted = granted,
            )
        }
        return mapped to null
    }

    private fun JsonObjectBuilder.putIfaceArray(ifaces: List<IfaceInfo>) {
        putJsonArray("interfaces") {
            ifaces.forEach { iface ->
                add(buildJsonObject {
                    put("index", iface.index)
                    put("class", iface.cls)
                    put("subclass", iface.sub)
                    put("protocol", iface.proto)
                })
            }
        }
    }

    private fun candidateJson(info: UsbDevInfo): JsonObject {
        val m = info.match
        return buildJsonObject {
            put("deviceId", info.deviceId)
            put("vendorId", UsbEthernetRules.hex4(info.vendorId))
            put("productId", UsbEthernetRules.hex4(info.productId))
            putNullable("chip", m?.label)
            putNullable("driver", m?.driver)
            putNullable("gkiBuild", m?.let { gkiBuildStr(it.gkiBuild) })
            putNullable("gkiNote", m?.let { gkiNote(it.gkiBuild) })
            putNullable("matchedBy", m?.matchedBy)
            putNullable("permissionGranted", info.permissionGranted)
            putIfaceArray(info.interfaces)
        }
    }

    private fun listUsbDeviceJson(info: UsbDevInfo): JsonObject {
        val m = info.match
        val iface0 = info.interfaces.firstOrNull()
        return buildJsonObject {
            put("deviceId", info.deviceId)
            put("vendorId", UsbEthernetRules.hex4(info.vendorId))
            put("productId", UsbEthernetRules.hex4(info.productId))
            putNullable("firstInterfaceClass", iface0?.cls)
            putNullable("firstInterfaceSubclass", iface0?.sub)
            putNullable("firstInterfaceProtocol", iface0?.proto)
            putIfaceArray(info.interfaces)
            putNullable("chip", m?.label)
            putNullable("driver", m?.driver)
            putNullable("gkiBuild", m?.let { gkiBuildStr(it.gkiBuild) })
            putNullable("gkiNote", m?.let { gkiNote(it.gkiBuild) })
            putNullable("matchedBy", m?.matchedBy)
            putNullable("permissionGranted", info.permissionGranted)
        }
    }

    private fun gkiBuildStr(build: GkiBuild): String = when (build) {
        GkiBuild.ALL -> "all"
        GkiBuild.FROM_6_6 -> "from_6.6"
        GkiBuild.NONE -> "none"
    }

    private fun gkiNote(build: GkiBuild): String = when (build) {
        GkiBuild.ALL -> "GKI 上游默认编入"
        GkiBuild.FROM_6_6 -> "GKI 上游 android14-6.1 未编入，android15-6.6 起默认编入"
        GkiBuild.NONE -> "GKI 上游默认未编入，vendor 内核可能自行启用"
    }

    /* ----------------------------- networks ----------------------------- */

    private fun collectEthernetNetworks(cm: ConnectivityManager?): Pair<List<EthNetInfo>, String?> {
        if (cm == null) return emptyList<EthNetInfo>() to "ConnectivityManager 不可用"
        val netResult = runCatching { cm.allNetworks }
        val networks = netResult.getOrNull()
            ?: return emptyList<EthNetInfo>() to ("allNetworks 异常: " + (netResult.exceptionOrNull()?.message ?: "未知错误"))
        val out = ArrayList<EthNetInfo>()
        var partialError: String? = null
        for (network in networks) {
            val capsResult = runCatching { cm.getNetworkCapabilities(network) }
            if (capsResult.isFailure) {
                if (partialError == null) {
                    partialError = "getNetworkCapabilities 异常: " +
                        (capsResult.exceptionOrNull()?.message ?: capsResult.exceptionOrNull()?.javaClass?.simpleName ?: "未知错误")
                }
                continue
            }
            val caps = capsResult.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val lpResult = runCatching { cm.getLinkProperties(network) }
            if (lpResult.isFailure && partialError == null) {
                partialError = "getLinkProperties 异常: " +
                    (lpResult.exceptionOrNull()?.message ?: lpResult.exceptionOrNull()?.javaClass?.simpleName ?: "未知错误")
            }
            val lp = lpResult.getOrNull()
            val ifaceName = lp?.interfaceName?.takeIf { it.isNotBlank() }
            val ipv4 = ArrayList<String>()
            val ipv6 = ArrayList<String>()
            runCatching { lp?.linkAddresses }.getOrNull().orEmpty().forEach { la ->
                val addr = la.address ?: return@forEach
                val text = addr.hostAddress?.let { "$it/${la.prefixLength}" } ?: return@forEach
                when (addr) {
                    is Inet4Address -> ipv4.add(text)
                    is Inet6Address -> ipv6.add(text)
                }
            }
            val dns = runCatching { lp?.dnsServers }.getOrNull().orEmpty()
                .mapNotNull { it?.hostAddress }
            val domains = lp?.domains?.takeIf { it.isNotEmpty() }
            val mtu = lp?.mtu?.takeIf { it > 0 }
            val upKbps = caps.linkUpstreamBandwidthKbps
            val downKbps = caps.linkDownstreamBandwidthKbps
            val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val dhcpServer = if (Build.VERSION.SDK_INT >= 30) {
                runCatching { lp?.dhcpServerAddress?.hostAddress }.getOrNull()
            } else {
                null
            }
            val json = buildJsonObject {
                putNullable("interfaceName", ifaceName)
                putJsonArray("ipv4") { ipv4.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("ipv6") { ipv6.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("dns") { dns.forEach { add(JsonPrimitive(it)) } }
                putNullable("domains", domains)
                putNullable("mtu", mtu)
                put("linkUpKbps", upKbps)
                put("linkDownKbps", downKbps)
                put("metered", metered)
                put("vpn", vpn)
                putNullable("dhcpServer", dhcpServer)
            }
            out.add(EthNetInfo(ifaceName, vpn, json))
        }
        return out to partialError
    }

    /* ----------------------------- interfaces --------------------------- */

    private fun readSysText(name: String, attr: String): String? =
        runCatching { File("/sys/class/net/$name/$attr").readText().trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }

    private fun readSysInt(name: String, attr: String): Int? =
        readSysText(name, attr)?.toIntOrNull()

    private fun collectInterfaces(
        sampleTarget: String?,
        sampleRxBps: Double?,
        sampleTxBps: Double?,
    ): Pair<List<IfaceSummary>, String?> {
        val enumResult = runCatching { NetworkInterface.getNetworkInterfaces() }
        val raw = enumResult.getOrNull()
            ?: return emptyList<IfaceSummary>() to
                ("getNetworkInterfaces 异常: " + (enumResult.exceptionOrNull()?.message ?: "返回 null"))
        val (list, iterError) = UsbEthernetRules.drainSafely(
            hasMore = { raw.hasMoreElements() },
            nextItem = { raw.nextElement() },
        )
        val summaries = list.mapNotNull { ni ->
            val name = runCatching { ni.name }.getOrNull() ?: return@mapNotNull null
            val displayName = runCatching { ni.displayName }.getOrNull() ?: name
            val up = runCatching { ni.isUp }.getOrNull()
            val mtu = runCatching { ni.mtu }.getOrNull()?.takeIf { it > 0 }
            val mac = UsbEthernetRules.normalizeMac(runCatching { ni.hardwareAddress }.getOrNull())
            val rxBytes = interfaceTrafficBytes(name, rx = true)
            val txBytes = interfaceTrafficBytes(name, rx = false)
            val addresses = runCatching { ni.interfaceAddresses }.getOrNull().orEmpty()
                .mapNotNull { ia ->
                    ia?.address?.hostAddress?.let { "${it}/${ia.networkPrefixLength}" }
                }
                .sorted()
            val isVirtual = runCatching { ni.isVirtual }.getOrDefault(false)
            val speedMbps = readSysInt(name, "speed")?.takeIf { it > 0 }
            val operstate = readSysText(name, "operstate")
            val carrier = readSysInt(name, "carrier")
            val likely = UsbEthernetRules.isLikelyEthernetName(name)
            val namingMatch = UsbEthernetRules.ethNamingMatch(name)
            val rxBps = if (name == sampleTarget) sampleRxBps else null
            val txBps = if (name == sampleTarget) sampleTxBps else null
            val json = buildJsonObject {
                put("name", name)
                put("displayName", displayName)
                putNullable("up", up)
                putNullable("mtu", mtu)
                putNullable("mac", mac)
                putNullable("rxBytes", rxBytes)
                putNullable("txBytes", txBytes)
                putNullable("rxBps", rxBps)
                putNullable("txBps", txBps)
                putNullable("speedMbps", speedMbps)
                putNullable("operstate", operstate)
                putNullable("carrier", carrier)
                putJsonArray("addresses") { addresses.forEach { add(JsonPrimitive(it)) } }
                put("isVirtual", isVirtual)
                put("likelyEthernet", likely)
                put("ethNamingMatch", namingMatch)
            }
            IfaceSummary(name, likely, namingMatch, json)
        }
        return summaries.sortedBy { it.name } to iterError
    }

    /** 接口级 TrafficStats 计数仅 API 31+ 可读；不可读或异常返回 null。 */
    private fun interfaceTrafficBytes(name: String, rx: Boolean): Long? {
        if (Build.VERSION.SDK_INT < 31) return null
        val v = runCatching {
            if (rx) TrafficStats.getRxBytes(name) else TrafficStats.getTxBytes(name)
        }.getOrNull() ?: return null
        return v.takeIf { it >= 0 }
    }

    /* ------------------------------ actions ----------------------------- */

    private suspend fun statusAction(
        cm: ConnectivityManager?,
        usbInfos: List<UsbDevInfo>,
        usbError: String?,
        sampleMs: Int,
    ): String {
        val (ethNets, netError) = collectEthernetNetworks(cm)
        var note: String? = null
        var sampleTarget: String? = null
        var elapsedMs: Long? = null
        var rxBps: Double? = null
        var txBps: Double? = null
        if (sampleMs > 0) {
            val target = (
                ethNets.firstOrNull { !it.vpn && !it.interfaceName.isNullOrBlank() }
                    ?: ethNets.firstOrNull { !it.interfaceName.isNullOrBlank() }
                )?.interfaceName
            if (target == null) {
                note = "未找到以太网接口，未采样"
            } else {
                sampleTarget = target
                val rx0 = interfaceTrafficBytes(target, rx = true)
                val tx0 = interfaceTrafficBytes(target, rx = false)
                val t0 = SystemClock.elapsedRealtime()
                delay(sampleMs.toLong())
                val rx1 = interfaceTrafficBytes(target, rx = true)
                val tx1 = interfaceTrafficBytes(target, rx = false)
                val t1 = SystemClock.elapsedRealtime()
                elapsedMs = t1 - t0
                rxBps = if (rx0 != null && rx1 != null) UsbEthernetRules.rateBps(rx1 - rx0, elapsedMs) else null
                txBps = if (tx0 != null && tx1 != null) UsbEthernetRules.rateBps(tx1 - tx0, elapsedMs) else null
                if (rxBps == null || txBps == null) {
                    note = "采样窗口内收发计数不可用或异常，未得到速率"
                }
            }
        }
        val (interfaces, ifaceError) = collectInterfaces(sampleTarget, rxBps, txBps)
        val candidates = usbInfos.mapNotNull { it.match }
        val ethIfaces = ethNets.mapNotNull { it.interfaceName }.filter { it.isNotBlank() }
        val candidateIfaces = interfaces.filter { it.likelyEthernet }.map { it.name }
        val guide = UsbEthernetRules.guide(
            connected = ethNets.isNotEmpty(),
            ethernetIfaces = ethIfaces,
            candidateIfaces = candidateIfaces,
            candidates = candidates,
            usbEnumerationFailed = usbError != null,
            networkEnumerationFailed = netError != null,
            interfacesEnumerationFailed = ifaceError != null,
        )
        val sampledIface = sampleTarget
        val sampledElapsed = elapsedMs
        return buildJsonObject {
            put("action", "status")
            put("usbDeviceCount", usbInfos.size)
            if (usbError != null) putNullable("usbEnumerationError", usbError)
            if (netError != null) putNullable("networkEnumerationError", netError)
            if (ifaceError != null) putNullable("interfacesEnumerationError", ifaceError)
            putJsonArray("usbEthernetCandidates") {
                usbInfos.filter { it.match != null }.forEach { add(candidateJson(it)) }
            }
            putJsonArray("ethernetNetworks") { ethNets.forEach { add(it.json) } }
            putJsonArray("interfaces") { interfaces.forEach { add(it.json) } }
            if (sampledIface != null && sampledElapsed != null) {
                put("sampleInterface", sampledIface)
                put("elapsedMs", sampledElapsed)
            }
            putJsonArray("guide") { guide.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("limits") { UsbEthernetRules.LIMITS.forEach { add(JsonPrimitive(it)) } }
            if (note != null) put("note", note)
        }.toString()
    }

    private fun listAction(usbInfos: List<UsbDevInfo>, usbError: String?): String {
        val (interfaces, ifaceError) = collectInterfaces(null, null, null)
        return buildJsonObject {
            put("action", "list")
            put("usbDeviceCount", usbInfos.size)
            if (usbError != null) putNullable("usbEnumerationError", usbError)
            if (ifaceError != null) putNullable("interfacesEnumerationError", ifaceError)
            putJsonArray("usbDevices") { usbInfos.forEach { add(listUsbDeviceJson(it)) } }
            put("interfaceCount", interfaces.size)
            putJsonArray("interfaces") { interfaces.forEach { add(it.json) } }
            putJsonArray("limits") { UsbEthernetRules.LIMITS.forEach { add(JsonPrimitive(it)) } }
        }.toString()
    }

    /* ------------------------------ helpers ----------------------------- */

    private fun JsonObjectBuilder.putNullable(key: String, value: String?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Int?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Long?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Double?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: Boolean?) {
        put(key, value?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}
