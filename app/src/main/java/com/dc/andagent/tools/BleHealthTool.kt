@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.dc.andagent.tools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.dc.andagent.bridge.PermissionBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * R157：BLE 标准健康档案只读读取工具。
 * 扫描/连接携带 Weight Scale 0x181D、Blood Pressure 0x1810、Body Composition 0x181B
 * 服务的设备，订阅测量特征通知/指示，把原始字节交给 [BleHealthCodec] 解析为规范 SI 字段。
 * 只读：不写测量/控制特征、不主动调用配对 API、不落盘 KV；仅写入订阅用 CCCD 0x2902。
 */
@SuppressLint("MissingPermission")
class BleHealthTool(private val context: Context, private val permissions: PermissionBroker) : Tool {
    override val name = "ble_health"
    override val description = "读取 BLE 标准健康档案：体重秤（Weight Scale 0x181D / Weight Measurement 0x2A9D）、血压计（Blood Pressure 0x1810 / Blood Pressure Measurement 0x2A35）、体成分（Body Composition 0x181B / Body Composition Measurement 0x2A9C）。先扫描携带对应服务 UUID 的设备（或直接给 address 连接），连接并订阅测量通知/指示，把原始字节解析为规范 SI 字段（kg/m/mmHg，kPa 按 SFLOAT 解码后换算，基础代谢 kJ）并返回记录列表、时间戳与测量状态位。只支持标准 GATT 档案：厂商私有协议（如多数小米/米家体脂秤）无法识别；多包体成分测量的分片不做跨包重组，每包独立解析；数值仅供个人记录参考，不构成医疗诊断。只读：不写测量/控制特征、不主动调用配对 API、不落盘 KV；仅会写入订阅用的 CCCD 描述符（0x2902），设备要求认证时系统可能弹出配对请求。"
    override val parameters = schemaOf(
        "service" to buildJsonObject {
            put("type", "string")
            put("description", "auto（默认，匹配三种标准服务之一）| weight（0x181D）| blood_pressure（0x1810）| body_composition（0x181B）")
            put("enum", JsonArray(listOf("auto", "weight", "blood_pressure", "body_composition").map { JsonPrimitive(it) }))
        },
        "address" to strParam("可选目标设备 MAC（如 AA:BB:CC:DD:EE:FF），提供时跳过扫描直接连接"),
        "duration_ms" to intParam("扫描窗口毫秒，默认 6000，范围 1000-15000"),
        "listen_ms" to intParam("订阅测量通知窗口毫秒，默认 8000，范围 1000-30000"),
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

    private suspend fun executeInner(args: JsonObject): String {
        val requestedService = (args.strArg("service") ?: "auto").trim().lowercase()
        if (requestedService !in setOf("auto", "weight", "blood_pressure", "body_composition")) {
            return "ERROR: service 仅支持 auto|weight|blood_pressure|body_composition"
        }
        val durationMs = (args.intArg("duration_ms") ?: 6000).coerceIn(1000, 15000)
        val listenMs = (args.intArg("listen_ms") ?: 8000).coerceIn(1000, 30000)
        val addressArg = args.strArg("address")?.trim()?.uppercase()

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        val mac: String
        val device: BluetoothDevice
        val deviceName: String?
        val rssi: Int?
        val scanMs: Int?

        if (addressArg != null) {
            val needed = if (Build.VERSION.SDK_INT >= 31) {
                listOf(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                emptyList()
            }
            if (!permissions.ensure(needed)) {
                return "ERROR: 蓝牙权限被拒绝（连接需要 BLUETOOTH_CONNECT）"
            }
            if (adapter == null || !adapter.isEnabled) return "ERROR: 蓝牙未开启或不支持 BLE"
            if (!BluetoothAdapter.checkBluetoothAddress(addressArg)) return "ERROR: MAC 地址格式无效"
            mac = addressArg
            device = runCatching { adapter.getRemoteDevice(mac) }.getOrNull()
                ?: return "ERROR: 无法获取设备 $mac"
            deviceName = runCatching { device.name }.getOrNull()
            rssi = null
            scanMs = null
        } else {
            val needed = if (Build.VERSION.SDK_INT >= 31) {
                listOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                )
            } else {
                listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (!permissions.ensure(needed)) {
                val permText = if (Build.VERSION.SDK_INT >= 31) {
                    "BLUETOOTH_SCAN/BLUETOOTH_CONNECT/ACCESS_FINE_LOCATION"
                } else {
                    "ACCESS_FINE_LOCATION"
                }
                return "ERROR: 蓝牙权限被拒绝（扫描需要 $permText）"
            }
            if (adapter == null || !adapter.isEnabled) return "ERROR: 蓝牙未开启或不支持 BLE"
            val scanner = adapter.bluetoothLeScanner ?: return "ERROR: 蓝牙未开启或不支持 BLE"
            val scanResult = scanForDevice(scanner, requestedService, durationMs)
            if (scanResult is ScanOutcome.Failed) {
                return "ERROR: BLE 扫描失败，代码 ${scanResult.code}"
            }
            if (scanResult !is ScanOutcome.Found) {
                return "ERROR: 扫描窗口内未发现标准健康档案设备（仅匹配广播含 0x181D/0x1810/0x181B 服务 UUID 的设备；可用 address 直连已知设备）"
            }
            mac = scanResult.mac
            device = scanResult.device
            deviceName = scanResult.name
            rssi = scanResult.rssi
            scanMs = scanResult.scanMs
        }

        return connectAndRead(
            device = device,
            mac = mac,
            deviceName = deviceName,
            rssi = rssi,
            scanMs = scanMs,
            requestedService = requestedService,
            listenMs = listenMs,
        )
    }

    /* ------------------------------- scanning ------------------------------ */

    private sealed class ScanOutcome {
        data class Found(
            val device: BluetoothDevice,
            val mac: String,
            val name: String?,
            val rssi: Int,
            val scanMs: Int,
        ) : ScanOutcome()

        data class Failed(val code: Int) : ScanOutcome()
    }

    private suspend fun scanForDevice(
        scanner: BluetoothLeScanner,
        requestedService: String,
        durationMs: Int,
    ): ScanOutcome? {
        val outcome = CompletableDeferred<ScanOutcome>()
        val startMs = SystemClock.elapsedRealtime()

        fun handle(result: ScanResult) {
            runCatching {
                if (requestedService == "auto") {
                    val uuids = result.scanRecord?.serviceUuids ?: return
                    var detected: String? = null
                    for (parcel in uuids) {
                        val kind = BleHealthCodec.serviceKeyForUuid(parcel.uuid.toString()) ?: continue
                        if (detected == null || priorityOf(kind) < priorityOf(detected)) detected = kind
                    }
                    if (detected == null) return
                }
                val device = result.device
                val mac = runCatching { device.address }.getOrNull() ?: return
                val name = result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull()
                val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                outcome.complete(
                    ScanOutcome.Found(
                        device = device,
                        mac = mac,
                        name = name,
                        rssi = result.rssi,
                        scanMs = elapsed,
                    ),
                )
            }
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handle(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { handle(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                outcome.complete(ScanOutcome.Failed(errorCode))
            }
        }

        val filters: List<ScanFilter> = if (requestedService == "auto") {
            emptyList()
        } else {
            val shortUuid = serviceUuidShort(requestedService)
            val parcel = BleUuids.toParcelUuid(shortUuid)
            if (parcel == null) emptyList() else listOf(
                ScanFilter.Builder().setServiceUuid(parcel).build(),
            )
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
            .build()

        return try {
            scanner.startScan(filters, settings, callback)
            withTimeoutOrNull(durationMs.toLong()) { outcome.await() }
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    private fun priorityOf(kind: String): Int = when (kind) {
        "weight" -> 0
        "blood_pressure" -> 1
        "body_composition" -> 2
        else -> 3
    }

    /* ------------------------------ GATT I/O ------------------------------- */

    private class HealthGattCallback : BluetoothGattCallback() {
        val connectLatch = CountDownLatch(1)
        val discoverLatch = CountDownLatch(1)
        val descriptorLatch = CountDownLatch(1)
        val readLatch = CountDownLatch(1)
        val connectState = AtomicInteger(-1)
        val connectStatus = AtomicInteger(-1)
        val discoverStatus = AtomicInteger(-1)
        val descriptorStatus = AtomicInteger(-1)
        val readStatus = AtomicInteger(-1)
        val readValue = AtomicReference<ByteArray?>(null)

        @Volatile var targetUuid: UUID? = null
        @Volatile var disconnected = false

        private val lock = Any()
        private val packets = ArrayList<ByteArray>()

        fun packetsSnapshot(): List<ByteArray> = synchronized(lock) { packets.toList() }

        private fun collect(characteristic: BluetoothGattCharacteristic?, raw: ByteArray?) {
            val target = targetUuid ?: return
            if (characteristic == null || characteristic.uuid != target) return
            if (raw == null) return
            val copy = raw.copyOf()
            synchronized(lock) {
                packets.add(copy)
            }
        }

        private fun signalRead(characteristic: BluetoothGattCharacteristic?, status: Int, value: ByteArray?) {
            val target = targetUuid
            if (target != null && characteristic != null && characteristic.uuid != target) return
            readStatus.set(status)
            readValue.set(value?.copyOf())
            readLatch.countDown()
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            connectState.set(newState)
            connectStatus.set(status)
            connectLatch.countDown()
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnected = true
                discoverLatch.countDown()
                descriptorLatch.countDown()
                readLatch.countDown()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            discoverStatus.set(status)
            discoverLatch.countDown()
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorStatus.set(status)
            descriptorLatch.countDown()
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            signalRead(characteristic, status, characteristic.value)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            signalRead(characteristic, status, value)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            collect(characteristic, characteristic.value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            collect(characteristic, value)
        }
    }

    private suspend fun awaitLatch(latch: CountDownLatch, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (latch.count > 0L) delay(20)
            true
        } ?: false

    private suspend fun connectAndRead(
        device: BluetoothDevice,
        mac: String,
        deviceName: String?,
        rssi: Int?,
        scanMs: Int?,
        requestedService: String,
        listenMs: Int,
    ): String {
        val cb = HealthGattCallback()
        val gatt = runCatching {
            device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull() ?: return "ERROR: GATT 连接无法启动（设备可能仅支持经典蓝牙，或蓝牙栈忙）"

        var notifyEnabled = false
        var cccd: BluetoothGattDescriptor? = null
        var targetChar: BluetoothGattCharacteristic? = null

        try {
            if (!awaitLatch(cb.connectLatch, 8000)) return "ERROR: GATT 连接超时（8s）"
            if (cb.connectState.get() != BluetoothProfile.STATE_CONNECTED) {
                return "ERROR: GATT 未连接（status=${cb.connectStatus.get()}，常见原因：设备不支持 BLE 或已被其他主机连接）"
            }
            if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) return "ERROR: 无法发起服务发现"
            if (!awaitLatch(cb.discoverLatch, 6000)) return "ERROR: 服务发现超时（6s）"
            if (cb.discoverStatus.get() != BluetoothGatt.GATT_SUCCESS) {
                return "ERROR: 服务发现失败（status=${cb.discoverStatus.get()}）"
            }

            val kind: String
            val service: BluetoothGattService
            if (requestedService != "auto") {
                kind = requestedService
                val svcUuid = serviceUuid(kind)
                service = svcUuid?.let { gatt.getService(it) }
                    ?: return "ERROR: 设备未暴露所选标准健康服务（$requestedService）"
            } else {
                val match = SERVICE_ORDER.firstNotNullOfOrNull { k ->
                    val uuid = serviceUuid(k) ?: return@firstNotNullOfOrNull null
                    gatt.getService(uuid)?.let { k to it }
                } ?: return "ERROR: 设备未暴露所选标准健康服务（auto）"
                kind = match.first
                service = match.second
            }

            val charUuid = BleHealthCodec.measurementUuid(kind)
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: return "ERROR: 无法解析测量特征 UUID（$kind）"
            val characteristic = service.getCharacteristic(charUuid)
                ?: return "ERROR: 服务 ${BleUuids.short(service.uuid.toString())} 缺少测量特征 ${BleUuids.short(charUuid.toString())}"
            targetChar = characteristic
            cb.targetUuid = charUuid

            val props = characteristic.properties
            val canNotify = props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            val canIndicate = props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            val canRead = props and BluetoothGattCharacteristic.PROPERTY_READ != 0

            val subscribed: String
            val packets: List<ByteArray>

            if (canNotify || canIndicate) {
                val descriptor = characteristic.getDescriptor(CCCD_UUID)
                    ?: return "ERROR: 测量特征没有 CCCD 0x2902 描述符"
                cccd = descriptor
                val localEnabled = runCatching {
                    gatt.setCharacteristicNotification(characteristic, true)
                }.getOrDefault(false)
                if (!localEnabled) {
                    return "ERROR: 启用本地通知失败（setCharacteristicNotification 返回 false）"
                }
                notifyEnabled = true
                val useNotify = canNotify && !canIndicate
                val cccdValue = if (useNotify) CccdCodec.enable() else CccdCodec.indicate()
                val writeStarted = runCatching {
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(descriptor, cccdValue) == BluetoothStatusCodes.SUCCESS
                    } else {
                        descriptor.value = cccdValue
                        gatt.writeDescriptor(descriptor)
                    }
                }.getOrDefault(false)
                if (!writeStarted) return "ERROR: 写 CCCD 失败（writeDescriptor 被拒绝）"
                if (!awaitLatch(cb.descriptorLatch, 6000)) return "ERROR: 写 CCCD 超时（6s）"
                if (cb.descriptorStatus.get() != BluetoothGatt.GATT_SUCCESS) {
                    return "ERROR: 写 CCCD 失败（status=${cb.descriptorStatus.get()}）"
                }
                subscribed = if (useNotify) "notify" else "indicate"

                val deadline = SystemClock.elapsedRealtime() + listenMs
                while (!cb.disconnected && SystemClock.elapsedRealtime() < deadline) {
                    delay(50)
                }
                packets = cb.packetsSnapshot()
            } else if (canRead) {
                subscribed = "read"
                if (!runCatching { gatt.readCharacteristic(characteristic) }.getOrDefault(false)) {
                    return "ERROR: 读取测量特征被拒绝"
                }
                if (!awaitLatch(cb.readLatch, 6000)) return "ERROR: 读取测量特征超时（6s）"
                if (cb.readStatus.get() != BluetoothGatt.GATT_SUCCESS) {
                    return "ERROR: 读取测量特征失败（status=${cb.readStatus.get()}）"
                }
                val raw = cb.readValue.get()
                packets = if (raw != null && raw.isNotEmpty()) listOf(raw.copyOf()) else emptyList()
            } else {
                return "ERROR: 测量特征既不可通知也不可读"
            }

            val measurements = ArrayList<JsonObject>()
            var parseErrors = 0
            for (p in packets) {
                val parsed = BleHealthCodec.parse(kind, p)
                if (parsed == null) parseErrors += 1 else measurements.add(parsed)
            }

            val guide: String? = if (measurements.isEmpty()) {
                when {
                    packets.isEmpty() && subscribed == "read" -> GUIDE_READ_EMPTY
                    packets.isEmpty() && cb.disconnected -> GUIDE_DISCONNECTED
                    packets.isEmpty() -> GUIDE_NO_NOTIFY
                    else -> "收到 ${packets.size} 条数据但均无法解析（parseErrors=$parseErrors）：可能为厂商私有格式或截断包"
                }
            } else {
                null
            }

            return buildJsonObject {
                put("status", "OK")
                put("service", kind)
                put("serviceUuid", serviceUuidShort(kind) ?: BleUuids.short(service.uuid.toString()))
                put("device", buildJsonObject {
                    put("mac", mac)
                    put("name", deviceName?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("rssi", rssi?.let { JsonPrimitive(it) } ?: JsonNull)
                })
                if (scanMs != null) put("scanMs", scanMs)
                put("subscribed", subscribed)
                put("notificationCount", packets.size)
                put("parseErrors", parseErrors)
                put("measurements", JsonArray(measurements))
                put("limits", JsonArray(LIMITS.map { JsonPrimitive(it) }))
                if (guide != null) put("guide", guide)
            }.toString()
        } finally {
            if (notifyEnabled) {
                runCatching {
                    targetChar?.let { gatt.setCharacteristicNotification(it, false) }
                    cccd?.let { d ->
                        val off = CccdCodec.disable()
                        if (Build.VERSION.SDK_INT >= 33) {
                            gatt.writeDescriptor(d, off)
                        } else {
                            d.value = off
                            gatt.writeDescriptor(d)
                        }
                    }
                }
            }
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    private fun serviceUuidShort(kind: String): String? = when (kind) {
        "weight" -> BleHealthCodec.WEIGHT_SERVICE
        "blood_pressure" -> BleHealthCodec.BP_SERVICE
        "body_composition" -> BleHealthCodec.BODY_SERVICE
        else -> null
    }

    private fun serviceUuid(kind: String): UUID? =
        BleUuids.expand(serviceUuidShort(kind))?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    private companion object {
        val CCCD_UUID: UUID = UUID.fromString(CccdCodec.UUID)
        val SERVICE_ORDER = listOf("weight", "blood_pressure", "body_composition")

        val LIMITS: List<String> = listOf(
            "只支持标准 GATT 档案（0x181D/0x1810/0x181B），厂商私有协议（如多数米家体脂秤）不识别",
            "多包（multiple packet）体成分测量的分片不做跨包重组，每包独立解析",
            "扫描只匹配广播中带对应服务 UUID 的设备，未广播服务 UUID 的设备不会被发现（可用 address 直连已知 MAC）",
            "血压/脉率按 IEEE-11073 SFLOAT 解码，基础代谢单位为 kJ；0xFFFF / SFLOAT 特殊值视为测量失败并省略或使该条解析失败；数值仅供个人记录参考，不构成医疗诊断",
            "只读：不写测量/控制特征、不主动调用配对 API、不落盘 KV；仅写入订阅用 CCCD 0x2902，设备要求认证时系统可能弹出配对请求；订阅窗口结束即断开",
        )

        const val GUIDE_NO_NOTIFY =
            "窗口内未收到测量通知：请让设备完成一次测量（站上秤/启动血压计）或增大 listen_ms；若设备使用厂商私有协议，标准 GATT 无法解析"
        const val GUIDE_READ_EMPTY =
            "读取未返回数据：特征读取成功但值为空；请让设备完成一次测量后重试或改用通知/指示订阅"
        const val GUIDE_DISCONNECTED =
            "连接在订阅窗口内断开：请确认设备在范围内、未被其他主机占用，并重试（可增大 listen_ms）"
    }
}
