package com.dc.andagent.tools

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream

/** A null or empty read means timeout. A successful read returns one USB transfer, at most max bytes. */
interface PtpTransport {
    fun write(bytes: ByteArray): Boolean
    fun read(max: Int, timeoutMs: Int): ByteArray?
}

class UsbPtpTransport(
    private val connection: UsbDeviceConnection,
    private val outEp: UsbEndpoint,
    private val inEp: UsbEndpoint,
    private val timeoutMs: Int = 2000,
) : PtpTransport {
    override fun write(bytes: ByteArray): Boolean {
        var offset = 0
        while (offset < bytes.size) {
            val part = bytes.copyOfRange(offset, bytes.size)
            val sent = connection.bulkTransfer(outEp, part, part.size, timeoutMs)
            if (sent <= 0) return false
            offset += sent
        }
        return true
    }
    override fun read(max: Int, timeoutMs: Int): ByteArray? {
        val buf = ByteArray(max)
        val n = connection.bulkTransfer(inEp, buf, max, timeoutMs)
        return if (n <= 0) null else buf.copyOf(n)
    }
}

class PtpProtocolException(message: String) : Exception(message)
class PtpStageException(val stage: String, cause: Throwable) : Exception("$stage: ${cause.message ?: cause.javaClass.simpleName}", cause)

private fun checkBytes(data: ByteArray, at: Int, count: Int) {
    if (at < 0 || count < 0 || at > data.size - count) throw PtpProtocolException("PTP 数据越界：offset=$at need=$count size=${data.size}")
}
fun readU16LE(data: ByteArray, at: Int): Int { checkBytes(data, at, 2); return (data[at].toInt() and 255) or ((data[at + 1].toInt() and 255) shl 8) }
fun readU16BE(data: ByteArray, at: Int): Int { checkBytes(data, at, 2); return ((data[at].toInt() and 255) shl 8) or (data[at + 1].toInt() and 255) }
fun readU32LE(data: ByteArray, at: Int): Long { checkBytes(data, at, 4); return (0..3).fold(0L) { v, i -> v or ((data[at + i].toLong() and 255) shl (8 * i)) } }
fun readU32BE(data: ByteArray, at: Int): Long { checkBytes(data, at, 4); return (0..3).fold(0L) { v, i -> (v shl 8) or (data[at + i].toLong() and 255) } }
private fun ByteArrayOutputStream.u16(v: Int) { write(v and 255); write((v ushr 8) and 255) }
private fun ByteArrayOutputStream.u32(v: Long) { repeat(4) { write(((v ushr (it * 8)) and 255).toInt()) } }

data class PtpContainer(val type: Int, val code: Int, val transaction: Long, val params: List<Long> = emptyList(), val payload: ByteArray = byteArrayOf())
fun encodePtpContainer(c: PtpContainer): ByteArray = ByteArrayOutputStream().apply {
    val body = if (c.type == 1 || c.type == 3) c.params.size * 4 else c.payload.size
    u32((12 + body).toLong()); u16(c.type); u16(c.code); u32(c.transaction)
    if (c.type == 1 || c.type == 3) c.params.forEach { u32(it) } else write(c.payload)
}.toByteArray()
fun decodePtpContainer(bytes: ByteArray): PtpContainer {
    val len = readU32LE(bytes, 0)
    if (len != bytes.size.toLong() || len < 12) throw PtpProtocolException("PTP 容器长度错误：$len/${bytes.size}")
    val type = readU16LE(bytes, 4)
    val params = if (type == 1 || type == 3) {
        if ((bytes.size - 12) % 4 != 0) throw PtpProtocolException("PTP 参数长度错误")
        (12 until bytes.size step 4).map { readU32LE(bytes, it) }
    } else emptyList()
    return PtpContainer(type, readU16LE(bytes, 6), readU32LE(bytes, 8), params, if (type == 2) bytes.copyOfRange(12, bytes.size) else byteArrayOf())
}

data class EosEvent(val code: Long, val dpc: Long?, val value: ByteArray) {
    fun summary(): String = "code=%04x%s%s".format(code, dpc?.let { " dpc=%04x".format(it) } ?: "", if (value.isNotEmpty()) " value=${value.take(16).joinToString("") { "%02x".format(it.toInt() and 255) }}" else "")
}
/** ptp-pack.c:1842-1849,1945-1964,2213+. Truncated tail is ignored after valid records. */
fun parseEosEvents(data: ByteArray): List<EosEvent> {
    val result = mutableListOf<EosEvent>()
    var at = 0
    while (data.size - at >= 8) {
        val size = readU32BE(data, at)
        val code = readU32BE(data, at + 4)
        if (size == 8L && code == 0L) break
        if (size < 8 || size > data.size - at) break
        val end = at + size.toInt()
        val dpc = if (code == 0xC189L && size >= 12) readU32BE(data, at + 8) else null
        result += EosEvent(code, dpc, data.copyOfRange(at + if (dpc != null) 12 else 8, end))
        at = end
    }
    return result
}

data class PtpDeviceInfo(val model: String, val deviceVersion: String, val serialNumber: String, val vendorExtensionId: Long, val operationsSupported: Set<Int>)
data class ShutterResult(val shutterCount: Long, val model: String, val serial: String, val firmware: String, val eventsScanned: Int, val steps: List<String>, val events: List<EosEvent>)

class CanonEosClient(private val transport: PtpTransport, private val packetSize: Int = 512, timeoutMs: Int = 2000, budgetMs: Int = 8000) {
    private val timeout = timeoutMs.coerceIn(1, 2000)
    private val deadline = System.nanoTime() + budgetMs.coerceIn(1, 8000) * 1_000_000L
    private var tx = 0L
    private var pending = byteArrayOf()
    private var sessionOpen = false
    private val steps = mutableListOf<String>()
    val observedEvents = mutableListOf<EosEvent>()
    var eventsScanned = 0; private set

    private fun nextRead(): ByteArray {
        val left = ((deadline - System.nanoTime()) / 1_000_000).toInt()
        if (left <= 0) throw PtpProtocolException("总预算 8s 已耗尽")
        return transport.read(packetSize, minOf(timeout, left))?.takeIf { it.isNotEmpty() }
            ?: throw PtpProtocolException("bulk IN 超时")
    }
    private fun exact(n: Int): ByteArray {
        val out = ByteArrayOutputStream()
        while (out.size() < n) {
            if (pending.isEmpty()) pending = readPacket()
            val take = minOf(n - out.size(), pending.size)
            out.write(pending, 0, take)
            pending = pending.copyOfRange(take, pending.size)
        }
        return out.toByteArray()
    }
    private fun receive(): PtpContainer {
        val header = exact(12)
        val len = readU32LE(header, 0)
        val type = readU16LE(header, 4)
        val code = readU16LE(header, 6)
        val tid = readU32LE(header, 8)
        val body = if (len == 0xFFFF_FFFFL) {
            if (type != 2) throw PtpProtocolException("未知长度仅允许数据相位")
            val out = ByteArrayOutputStream()
            // Header was read in packetSize transfers. The last transfer may already be short.
            if (pending.isNotEmpty()) { out.write(pending); pending = byteArrayOf() }
            if (lastReadSize == packetSize) {
                do {
                    val chunk = try { nextRead() } catch (e: PtpProtocolException) {
                        if (e.message == "bulk IN 超时") break else throw e
                    }
                    out.write(chunk)
                } while (chunk.size == packetSize && out.size() <= 1_048_576)
            }
            out.toByteArray()
        } else {
            if (len < 12 || len > 1_048_588) throw PtpProtocolException("PTP 容器长度非法：$len")
            exact((len - 12).toInt())
        }
        if (type == 3 && body.size > 20) throw PtpProtocolException("PTP 响应参数过长")
        return PtpContainer(type, code, tid, if (type == 3) (body.indices step 4).map { readU32LE(body, it) } else emptyList(), if (type == 2) body else byteArrayOf())
    }
    private var lastReadSize = 0
    private fun readPacket(): ByteArray { val v = nextRead(); lastReadSize = v.size; return v }
    private fun transact(code: Int, params: List<Long> = emptyList(), dataIn: Boolean = false): ByteArray {
        val id = tx++
        if (System.nanoTime() >= deadline) throw PtpProtocolException("总预算 8s 已耗尽")
        if (!transport.write(encodePtpContainer(PtpContainer(1, code, id, params)))) throw PtpProtocolException("bulk OUT 失败")
        var response = receive()
        var payload = byteArrayOf()
        if (response.type == 2) {
            if (!dataIn || response.code != code || response.transaction != id) throw PtpProtocolException("意外 PTP 数据相位")
            payload = response.payload
            response = receive()
        }
        if (response.type != 3 || response.transaction != id) throw PtpProtocolException("PTP 响应事务不匹配")
        if (response.code != 0x2001) throw PtpProtocolException("PTP 响应 0x%04x".format(response.code))
        if (dataIn && payload.isEmpty() && code == 0x1001) throw PtpProtocolException("GetDeviceInfo 无数据")
        return payload
    }
    private inline fun <T> stage(name: String, block: () -> T): T = try { block().also { steps += "$name OK" } } catch (e: Exception) { steps += "$name ERROR: ${e.message}"; throw PtpStageException(name, e) }
    fun deviceInfo(): PtpDeviceInfo = stage("GetDeviceInfo") { parseDeviceInfo(transact(0x1001, dataIn = true)) }
    fun openSession() { stage("OpenSession") {
        // libgphoto2 ptp.c:1988-2000 resets Transaction_ID to zero for OpenSession.
        tx = 0
        transact(0x1002, listOf(1)); sessionOpen = true
    } }
    fun closeSession() { if (sessionOpen) { transact(0x1003); sessionOpen = false } }
    fun setRemoteMode(mode: Int) { stage("SetRemoteMode") { transact(0x9114, listOf(mode.toLong())) } }
    fun setEventMode() { stage("SetEventMode") { transact(0x9115, listOf(1)) } }
    fun getEventRaw(): ByteArray = stage("GetEvent") { transact(0x9116, dataIn = true) }
    fun readShutter(): ShutterResult = runSequence(false)
    fun dumpEvents(): ShutterResult = runSequence(true)
    private fun runSequence(dump: Boolean): ShutterResult {
        val info = deviceInfo()
        if (info.vendorExtensionId != 0xBL) throw PtpStageException("GetDeviceInfo", PtpProtocolException("非 PTP/EOS 模式：VendorExtensionID=0x%08x".format(info.vendorExtensionId)))
        try {
            openSession()
            val mode = when (info.model) {
                "Canon EOS M6 Mark II" -> 1
                "Canon PowerShot SX720 HS", "Canon PowerShot SX600 HS", "Canon PowerShot G5 X" -> 0x11
                else -> if (info.model.startsWith("Canon EOS M")) 0x15 else 1
            }
            try { setRemoteMode(mode) } catch (_: PtpStageException) { /* Some bodies reject this; continue, as requested. */ }
            setEventMode()
            repeat(6) { round ->
                // Keep the total GetEvent count at six; the optional request precedes the last poll.
                if (round == 5 && !dump && 0x9127 in info.operationsSupported) {
                    try { stage("RequestDevicePropValue") { transact(0x9127, listOf(0xD1AC)) } } catch (_: PtpStageException) { }
                }
                val events = parseEosEvents(getEventRaw())
                eventsScanned++
                observedEvents += events
                val shutter = events.firstOrNull { it.code == 0xC189L && it.dpc == 0xD1ACL && it.value.size >= 4 }
                if (shutter != null && !dump) return ShutterResult(readU32BE(shutter.value, 0), info.model, info.serialNumber, info.deviceVersion, eventsScanned, steps.toList(), observedEvents.toList())
                if (dump && events.isEmpty()) return ShutterResult(-1, info.model, info.serialNumber, info.deviceVersion, eventsScanned, steps.toList(), observedEvents.toList())
            }
            if (dump) return ShutterResult(-1, info.model, info.serialNumber, info.deviceVersion, eventsScanned, steps.toList(), observedEvents.toList())
            throw PtpStageException("属性缺失", PtpProtocolException("D1AC 未出现在 $eventsScanned 轮事件中，该机型可能不暴露"))
        } finally { try { closeSession() } catch (_: Exception) { } }
    }
    private fun parseDeviceInfo(data: ByteArray): PtpDeviceInfo {
        var at = 0
        fun u16(): Int = readU16LE(data, at).also { at += 2 }
        fun u32(): Long = readU32LE(data, at).also { at += 4 }
        fun string(): String {
            checkBytes(data, at, 1)
            val count = data[at++].toInt() and 255
            val bytes = count * 2
            checkBytes(data, at, bytes)
            val s = if (count == 0) "" else String(data, at, bytes, Charsets.UTF_16LE).trimEnd('\u0000')
            at += bytes
            return s
        }
        fun array(): Set<Int> {
            val count = u32()
            if (count > (data.size - at) / 2) throw PtpProtocolException("DeviceInfo 数组越界")
            return (0 until count.toInt()).map { u16() }.toSet()
        }
        u16(); val vendor = u32(); u16(); string(); u16()
        val ops = array(); repeat(4) { array() }
        string() // manufacturer
        val model = string(); val version = string(); val serial = string()
        return PtpDeviceInfo(model, version, serial, vendor, ops)
    }
}

class CanonShutterTool(private val context: Context, override val name: String = "canon_shutter") : Tool {
    override val description = "USB PTP 读取佳能 EOS 快门数、机身型号、序列号和固件；先 otg_request(permission=usb)。单反通常可读，微单可能不暴露 D1AC。"
    override val parameters = schemaOf("action" to strParam("read（默认）| probe | dump"), "device_id" to intParam("usb_list 的 deviceId"), "vid_pid" to strParam("VID:PID；省略默认佳能 VID 04a9"), "timeout_ms" to intParam("单次 bulk 超时，最多 2000ms"))
    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if ((args.strArg("action") ?: "read") == "probe") return@withContext probe(usb)
        var stage = "发现设备"
        try {
            val id = args.intArg("device_id")
            val pair = args.strArg("vid_pid")?.lowercase()?.removePrefix("0x")?.replace("0x", "")
            val matches = usb.deviceList.values.filter { d -> if (id != null) d.deviceId == id else if (pair != null) "%04x:%04x".format(d.vendorId, d.productId) == pair else d.vendorId == 0x04a9 }
            if (matches.size != 1) throw PtpProtocolException(if (matches.isEmpty()) "未找到佳能 USB 设备；先调用 usb_list" else "多个设备匹配，请指定 device_id")
            val device = matches.single()
            val selected = selectPtpInterface(device) ?: throw PtpProtocolException("未找到 PTP 接口及 bulk IN/OUT 端点")
            stage = "权限"
            if (!usb.hasPermission(device)) throw PtpProtocolException("USB 未授权；先调用 otg_request(permission=usb)")
            stage = "openDevice"
            val connection = usb.openDevice(device) ?: throw PtpProtocolException("UsbManager.openDevice 失败")
            var claimed = false
            try {
                stage = "claimInterface"
                if (!connection.claimInterface(selected.first, true)) throw PtpProtocolException("claimInterface 失败；接口可能被占用")
                claimed = true
                val client = CanonEosClient(UsbPtpTransport(connection, selected.second, selected.third), selected.third.maxPacketSize.coerceAtLeast(8), args.intArg("timeout_ms") ?: 2000)
                val action = args.strArg("action") ?: "read"
                val result = when (action) { "read" -> client.readShutter(); "dump" -> client.dumpEvents(); else -> throw PtpProtocolException("未知 action: $action") }
                if (action == "dump") {
                    val summaries = result.events.take(40).map { it.summary() }
                    buildJsonObject { put("status", "OK"); put("model", result.model); put("eventsScanned", result.eventsScanned); put("eventCount", result.events.size); put("events", buildJsonArray { summaries.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }); put("steps", result.steps.joinToString("; ")) }.toString().take(4096)
                } else buildJsonObject { put("status", "OK"); put("model", result.model); put("serial", result.serial); put("firmware", result.firmware); put("shutterCount", result.shutterCount); put("eventsScanned", result.eventsScanned); put("tookMs", (System.nanoTime() - started) / 1_000_000) }.toString()
            } catch (e: PtpStageException) { throw e }
            finally { if (claimed) connection.releaseInterface(selected.first); connection.close() }
        } catch (e: PtpStageException) { "ERROR: ${e.message}" }
        catch (e: Exception) { "ERROR: $stage: ${e.message ?: e.javaClass.simpleName}" }
    }
    private fun selectPtpInterface(device: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass != 6 && !(iface.interfaceClass == 255 && iface.interfaceSubclass == 1 && iface.interfaceProtocol == 1)) continue
            val eps = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
            val out = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
            val input = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
            if (out != null && input != null) return Triple(iface, out, input)
        }
        return null
    }
    private fun probe(usb: UsbManager): String = buildJsonObject {
        put("status", "OK")
        put("devices", buildJsonArray {
            usb.deviceList.values.forEach { d -> add(buildJsonObject {
                put("deviceId", d.deviceId); put("vid", "%04x".format(d.vendorId)); put("pid", "%04x".format(d.productId))
                put("interfaces", buildJsonArray { (0 until d.interfaceCount).forEach { i -> val f = d.getInterface(i); add(buildJsonObject {
                    put("id", f.id); put("class", f.interfaceClass); put("subclass", f.interfaceSubclass); put("protocol", f.interfaceProtocol)
                    put("endpoints", buildJsonArray { (0 until f.endpointCount).forEach { j -> val e = f.getEndpoint(j); add(buildJsonObject { put("address", "0x%02x".format(e.address)); put("type", e.type); put("direction", if (e.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT") }) } })
                }) } })
            }) }
        })
    }.toString()
}
