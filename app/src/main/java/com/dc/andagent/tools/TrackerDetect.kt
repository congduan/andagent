package com.dc.andagent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * R156：BLE 追踪网络设备广播识别规则（纯 JVM，不依赖 Android）。
 * 仅按公开广播字节字段归类，不确定一律返回 null。
 */
data class TrackerHit(
    val kind: String,
    val label: String,
    val vendor: String,
    /** 载荷派生身份（小写 hex）；无法从载荷取得时为 null，由 session 回落到 MAC。 */
    val identity: String?,
    /** payload | mac */
    val identitySource: String,
    /** 仅 Apple：full | medium | low | very_low */
    val battery: String? = null,
    /** 仅 Apple：状态字节原值 0..255。 */
    val statusByte: Int? = null,
)

object TrackerDetectRules {
    private val UUID128 = Regex("^0000([0-9a-f]{4})-0000-1000-8000-00805f9b34fb$")
    private val UUID16 = Regex("^[0-9a-f]{4}$")
    private const val HEX = "0123456789abcdef"

    /**
     * 把 UUID 文本归一化为 4 位小写 hex 短串。
     * 支持完整 128 位基础 UUID 与 4 位短串；其它输入返回 null（不抛异常）。
     */
    internal fun uuid16(s: String): String? {
        return try {
            val t = s.trim().lowercase()
            UUID128.matchEntire(t)?.groupValues?.get(1)?.takeIf { UUID16.matches(it) }
                ?: t.takeIf { UUID16.matches(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun hex(bytes: ByteArray): String = buildString {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX[v ushr 4])
            append(HEX[v and 0x0F])
        }
    }

    /**
     * 按 Apple 0x004C → Samsung FD5A → Samsung FD69 → Tile FEED → Chipolo FE33 → PebbleBee FA25
     * 的顺序判定，命中即返回。
     */
    fun classify(
        manufacturers: List<Pair<Int, ByteArray>>,
        serviceData: Map<String, ByteArray>,
        serviceUuids: List<String>,
    ): TrackerHit? {
        return try {
            classifyInner(manufacturers, serviceData, serviceUuids)
        } catch (_: Throwable) {
            null
        }
    }

    private fun classifyInner(
        manufacturers: List<Pair<Int, ByteArray>>,
        serviceData: Map<String, ByteArray>,
        serviceUuids: List<String>,
    ): TrackerHit? {
        val data = LinkedHashMap<String, ByteArray>()
        for ((key, value) in serviceData) {
            val id = uuid16(key) ?: continue
            data[id] = value
        }
        val uuids = serviceUuids.mapNotNull { uuid16(it) }.toSet()

        // Apple Find My 网络：0x004C，载荷 0x12 0x19 前缀，第 3 字节为类型/电量位域。
        for ((companyId, payload) in manufacturers) {
            if (companyId != 0x004C) continue
            if (payload.size < 3) continue
            if ((payload[0].toInt() and 0xFF) != 0x12 || (payload[1].toInt() and 0xFF) != 0x19) continue
            val status = payload[2].toInt() and 0xFF
            val typeBits = (status and 0x30) ushr 4
            val kind: String
            val label: String
            when (typeBits) {
                1 -> { kind = "airtag"; label = "AirTag" }
                2 -> { kind = "apple_findmy"; label = "Apple Find My 网络配件（第三方）" }
                else -> { kind = "apple_findmy_unknown"; label = "Apple Find My 设备（类型未知）" }
            }
            val battery = when ((status ushr 6) and 0x03) {
                0 -> "full"
                1 -> "medium"
                2 -> "low"
                else -> "very_low"
            }
            val identity = if (payload.size >= 11) hex(payload.copyOfRange(3, 11)) else null
            return TrackerHit(
                kind = kind,
                label = label,
                vendor = "Apple",
                identity = identity,
                identitySource = if (identity != null) "payload" else "mac",
                battery = battery,
                statusByte = status,
            )
        }

        // Samsung SmartTag：FD5A 服务数据，首字节高 5 位为 0x10。
        val smartTag = data["fd5a"]
        if (smartTag != null && smartTag.isNotEmpty() && ((smartTag[0].toInt() and 0xF8) == 0x10)) {
            val identity = if (smartTag.size >= 12) hex(smartTag.copyOfRange(4, 12)) else null
            return TrackerHit(
                kind = "samsung_smarttag",
                label = "Samsung SmartTag",
                vendor = "Samsung",
                identity = identity,
                identitySource = if (identity != null) "payload" else "mac",
            )
        }

        // Samsung Find My Mobile / SmartThings Find：FD69 服务数据，或仅广播了 FD69 UUID。
        val findMyMobile = data["fd69"]
        if (findMyMobile != null) {
            val identity = if (findMyMobile.size >= 13) hex(findMyMobile.copyOfRange(1, 13)) else null
            return TrackerHit(
                kind = "samsung_find_my_mobile",
                label = "Samsung Find My Mobile / SmartThings Find 设备",
                vendor = "Samsung",
                identity = identity,
                identitySource = if (identity != null) "payload" else "mac",
            )
        }
        if ("fd69" in uuids) {
            return TrackerHit(
                kind = "samsung_find_my_mobile",
                label = "Samsung Find My Mobile / SmartThings Find 设备",
                vendor = "Samsung",
                identity = null,
                identitySource = "mac",
            )
        }

        // Tile：FEED 服务数据，前两字节固定 0x02 0x00。
        val feed = data["feed"]
        if (feed != null && feed.size >= 2 &&
            (feed[0].toInt() and 0xFF) == 0x02 && (feed[1].toInt() and 0xFF) == 0x00
        ) {
            return TrackerHit(
                kind = "tile",
                label = "Tile 追踪器",
                vendor = "Tile",
                identity = null,
                identitySource = "mac",
            )
        }

        // Chipolo：FE33（服务 UUID 或服务数据）。
        if ("fe33" in uuids || data.containsKey("fe33")) {
            return TrackerHit(
                kind = "chipolo",
                label = "Chipolo 追踪器",
                vendor = "Chipolo",
                identity = null,
                identitySource = "mac",
            )
        }

        // PebbleBee：FA25（服务 UUID 或服务数据）。
        if ("fa25" in uuids || data.containsKey("fa25")) {
            return TrackerHit(
                kind = "pebblebee",
                label = "PebbleBee 追踪器",
                vendor = "PebbleBee",
                identity = null,
                identitySource = "mac",
            )
        }

        return null
    }
}

/**
 * 同一扫描窗口内的追踪器归并器（纯 JVM，线程安全）。
 * 归并键：kind + "|" + (identity ?: 大写 MAC ?: "unknown")。
 *
 * 所有状态（已见 MAC 集合、归并条目、处理失败计数、关闭标记）都由本对象的同一把锁保护：
 * `accept` 一次调用即原子完成「记 MAC + 归类归并」，`finish` 在同一把锁内关闭接收并生成快照，
 * 因此 devicesSeen / trackerCount / unknownDevices 一定来自同一时刻，不会出现跨对象撕裂。
 *
 * 时间字段口径：`ts` 由调用方传入「扫描开始后经过的相对毫秒」（单调时钟），本类原样保存，
 * 不再做二次归零；`firstSeenMs`/`lastSeenMs` 即该相对毫秒值。
 */
class TrackerScanSession {
    private class Entry(
        val hit: TrackerHit,
        var sightings: Int,
        var bestRssi: Int,
        var minRssi: Int,
        var lastRssi: Int,
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        var mac: String?,
        var name: String?,
    )

    private val entries = LinkedHashMap<String, Entry>()
    /** 命中的 tracker 的不同 MAC（用于推算 unknownDevices）。 */
    private val trackerMacs = LinkedHashSet<String>()
    /** 扫描窗口内出现过的所有非空 MAC（devicesSeen）。 */
    private val seenMacs = LinkedHashSet<String>()
    private var closed = false
    private var handlerErrors = 0

    private fun cleanMac(mac: String?): String? = mac?.trim()?.takeIf { it.isNotEmpty() }

    private fun cleanName(name: String?): String? = name?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 处理一条扫描结果：`mac` 表示这条广播来自哪个设备（未知设备也要传，用于 devicesSeen），
     * `hit` 为 null 表示未命中已知追踪网络签名。关闭后调用被忽略。
     */
    @Synchronized
    fun accept(mac: String?, hit: TrackerHit?, rssi: Int, ts: Long, name: String?) {
        if (closed) return
        val m = cleanMac(mac)
        if (m != null) seenMacs.add(m.uppercase())
        if (hit != null) record(hit, rssi, ts, m, name)
    }

    /** 已命中追踪器的一次上报（等价于 accept(mac, hit, ...)）。关闭后调用被忽略。 */
    @Synchronized
    fun add(hit: TrackerHit, rssi: Int, ts: Long, mac: String?, name: String?) {
        if (closed) return
        val m = cleanMac(mac)
        if (m != null) seenMacs.add(m.uppercase())
        record(hit, rssi, ts, m, name)
    }

    private fun record(hit: TrackerHit, rssi: Int, ts: Long, cleanMac: String?, name: String?) {
        if (cleanMac != null) trackerMacs.add(cleanMac.uppercase())
        val key = hit.kind + "|" + (hit.identity ?: cleanMac?.uppercase() ?: "unknown")
        val existing = entries[key]
        if (existing == null) {
            entries[key] = Entry(
                hit = hit,
                sightings = 1,
                bestRssi = rssi,
                minRssi = rssi,
                lastRssi = rssi,
                firstSeenMs = ts,
                lastSeenMs = ts,
                mac = cleanMac,
                name = cleanName(name),
            )
        } else {
            existing.sightings += 1
            if (rssi > existing.bestRssi) existing.bestRssi = rssi
            if (rssi < existing.minRssi) existing.minRssi = rssi
            existing.lastRssi = rssi
            if (ts > existing.lastSeenMs) existing.lastSeenMs = ts
            if (cleanMac != null) existing.mac = cleanMac
            val cleanN = cleanName(name)
            if (cleanN != null) existing.name = cleanN
        }
    }

    /** 单条广播解析/处理抛异常时累计（报告里 handlerErrors 字段仅在 >0 时出现）。 */
    @Synchronized
    fun noteHandlerError() {
        if (!closed) handlerErrors += 1
    }

    /** 已命中的 tracker 的不同 MAC 去重计数（用于推算 unknownDevices）。 */
    @Synchronized
    fun trackerMacCount(): Int = trackerMacs.size

    /**
     * 结束接收并在同一把锁内生成快照：关闭后 accept/add/noteHandlerError 均被忽略，
     * devicesSeen 取本窗口内出现过的所有 MAC 去重计数，trackerCount/unknownDevices 同刻计算。
     */
    @Synchronized
    fun finish(scannedMs: Int): String {
        closed = true
        return build(scannedMs, seenMacs.size)
    }

    /** 显式指定 devicesSeen 的只读报告（不关闭接收；供调用方自定义统计或测试使用）。 */
    @Synchronized
    fun reportJson(scannedMs: Int, devicesSeen: Int): String = build(scannedMs, devicesSeen)

    private fun build(scannedMs: Int, devicesSeen: Int): String {
        val list = entries.values.sortedWith(
            compareByDescending<Entry> { it.bestRssi }
                .thenByDescending { it.sightings }
                .thenBy { it.hit.kind }
                .thenBy { it.hit.identity ?: it.mac ?: "" }
        )
        val trackerCount = list.size
        val unknown = maxOf(0, devicesSeen - trackerMacs.size)
        return buildJsonObject {
            put("scannedMs", scannedMs)
            put("devicesSeen", devicesSeen)
            put("trackerCount", trackerCount)
            put("trackers", buildJsonArray {
                for (e in list) {
                    add(buildJsonObject {
                        put("kind", e.hit.kind)
                        put("label", e.hit.label)
                        put("vendor", e.hit.vendor)
                        put("identity", e.hit.identity?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("identitySource", e.hit.identitySource)
                        put("sightings", e.sightings)
                        put("bestRssi", e.bestRssi)
                        put("lastRssi", e.lastRssi)
                        put("minRssi", e.minRssi)
                        put("firstSeenMs", e.firstSeenMs)
                        put("lastSeenMs", e.lastSeenMs)
                        put("mac", e.mac?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("name", e.name?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("battery", e.hit.battery?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("statusByte", e.hit.statusByte?.let { JsonPrimitive(it) } ?: JsonNull)
                    })
                }
            })
            put("unknownDevices", unknown)
            put("limits", JsonArray(TrackerScanText.LIMITS.map { JsonPrimitive(it) }))
            if (handlerErrors > 0) put("handlerErrors", handlerErrors)
            if (trackerCount == 0) put("guide", TrackerScanText.GUIDE)
        }.toString()
    }
}

/** R156：面向用户的边界说明与空结果指引。 */
object TrackerScanText {
    val LIMITS: List<String> = listOf(
        "只识别公开广播签名（Apple 0x004C、Samsung 0xFD5A/0xFD69、Tile 0xFEED、Chipolo 0xFE33、PebbleBee 0xFA25）：按广播字节字段归类，Apple 类型位 0x20 只能判定为 Find My 网络配件，无法分辨具体品牌型号。",
        "地址与公钥会轮换（Apple 约 15 分钟一轮），identity 取自本次广播载荷片段，只用于同一窗口内归并；本工具不做跨时间、跨地点的持续关联，因此不能判断是否正在被跟踪。",
        "Google Find My Device 网络（0xFEAA，与 Eddystone 共用 UUID）未纳入识别以避免误报；Android 系统自带的未知跟踪器提醒不受影响。",
        "未命中已知签名的广播（含加密/自定义设备、旧款私有协议）一律计入 unknownDevices，不做猜测性归类。",
        "RSSI 受遮挡、手机壳与握持影响，只表示相对远近，不能用于精确定位。",
    )

    const val GUIDE =
        "未发现已知追踪网络设备：确认蓝牙已开启（Android 要求扫描时定位开关打开）、靠近目标并用更长的 duration_ms 再扫一次；普通蓝牙外设占多数时 trackerCount=0 属正常。若怀疑被跟踪，请隔一段时间在不同地点各扫一次，对比 identity 是否在同一轮换周期内重复出现（轮换后 identity 会变化）。"
}
