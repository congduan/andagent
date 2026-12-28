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
import com.dc.andagent.usb.BleHidStream
import com.dc.andagent.usb.HidKeyboardStream
import com.dc.andagent.usb.HidNotificationCollector
import com.dc.andagent.usb.HidOpGate
import com.dc.andagent.usb.HidReportDecoder
import com.dc.andagent.usb.HidReportLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * R159：BLE HID (HOGP) 遥控器/自拍杆/键盘按键只读读取工具。
 * 扫描/直连广播 HID 服务 0x1812 的设备，读取 Report Map 0x2A4B 与 Report 0x2A4D
 * （或 Boot 键盘输入 0x2A22），订阅通知并输出原始十六进制与按键 pressed/released 差分。
 * 只读：只写订阅用 CCCD 0x2902，不写 Protocol Mode/控制点/输出/Feature 特征，
 * 不主动调用配对 API、不切换 Boot 协议模式、不落盘 KV、不模拟按键。
 */
@SuppressLint("MissingPermission")
class BleHidTool(private val context: Context, private val permissions: PermissionBroker) : Tool {
    override val name = "ble_hid_read"
    override val description = "读取 BLE HID (HOGP) 遥控器/自拍杆/键盘的按键输入：扫描或直连广播 HID 服务 0x1812 的设备，读取 Report Map 0x2A4B 与 Report 0x2A4D（或 Boot 键盘输入 0x2A22），订阅通知并返回每条报告的原始十六进制；decode=auto（默认）按报告描述符解码键盘与消费类（媒体键）字段并输出按键 pressed/released 差分，decode=raw 只返回原始十六进制。支持标准 HOGP（HID 服务 0x1812 / Report Map 0x2A4B / Report 0x2A4D / Boot 键盘 0x2A22）。只读：只写订阅用 CCCD 0x2902，不写 Protocol Mode/控制点/输出报告、不主动调用配对 API、不落盘 KV。诚实边界：仅能读已广播/已连接且系统允许通知的 HID 设备；多数 BLE 遥控器需在系统蓝牙里先配对/绑定，设备要求加密链路时未配对会订阅失败；不切换 Boot 协议模式；Report Map 缺失、解析失败或字段布局超出支持范围（跨 Usage Page、未知/厂商页、无 Usage 字段、按钮数组或非 1 位按钮等）时退化为原始十六进制；厂商私有报告与加密通道无法解码；只读不模拟按键。"
    override val parameters = schemaOf(
        "address" to strParam("可选目标设备 MAC（如 AA:BB:CC:DD:EE:FF），提供时跳过扫描直接连接"),
        "duration_ms" to intParam("扫描窗口毫秒，默认 6000，范围 1000-15000"),
        "listen_ms" to intParam("订阅监听窗口毫秒，默认 8000，范围 1000-30000"),
        "max_reports" to intParam("最多处理的输入报告条数，默认 256，范围 1-1024"),
        "decode" to buildJsonObject {
            put("type", "string")
            put("description", "auto（默认，解析 Report Map 按描述符解码）| raw（只返回原始十六进制）")
            put("enum", JsonArray(listOf("auto", "raw").map { JsonPrimitive(it) }))
        },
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
        val decodeArg = (args.strArg("decode") ?: "auto").trim().lowercase()
        if (decodeArg !in setOf("auto", "raw")) {
            return "ERROR: decode 仅支持 auto|raw"
        }
        val durationMs = (args.intArg("duration_ms") ?: 6000).coerceIn(1000, 15000)
        val listenMs = (args.intArg("listen_ms") ?: 8000).coerceIn(1000, 30000)
        val maxReports = (args.intArg("max_reports") ?: 256).coerceIn(1, 1024)
        val addressArg = args.strArg("address")?.trim()?.uppercase()

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        val mac: String
        val device: BluetoothDevice
        val deviceName: String?
        val rssi: Int?
        val scanMs: Int?
        val method: String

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
            method = "address"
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
            val scanOutcome = scanForHid(scanner, durationMs)
            if (scanOutcome is ScanOutcome.Failed) {
                return "ERROR: BLE 扫描失败，代码 ${scanOutcome.code}"
            }
            if (scanOutcome !is ScanOutcome.Found) {
                return "ERROR: 扫描窗口内未发现 BLE HID 设备：请靠近设备并确认遥控器/自拍杆已进入配对广播模式，或直接传入 address 连接已知设备"
            }
            mac = scanOutcome.mac
            device = scanOutcome.device
            deviceName = scanOutcome.name
            rssi = scanOutcome.rssi
            scanMs = scanOutcome.scanMs
            method = scanOutcome.method
        }

        return connectAndRead(
            device = device,
            mac = mac,
            deviceName = deviceName,
            rssi = rssi,
            scanMs = scanMs,
            method = method,
            decodeArg = decodeArg,
            listenMs = listenMs,
            maxReports = maxReports,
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
            val method: String,
        ) : ScanOutcome()

        data class Failed(val code: Int) : ScanOutcome()
    }

    private suspend fun scanForHid(
        scanner: BluetoothLeScanner,
        durationMs: Int,
    ): ScanOutcome? {
        val outcome = CompletableDeferred<ScanOutcome>()
        val firstRef = AtomicReference<ScanOutcome.Found?>(null)
        val startMs = SystemClock.elapsedRealtime()

        fun foundFrom(result: ScanResult, method: String): ScanOutcome.Found? {
            val device = result.device
            val mac = runCatching { device.address }.getOrNull() ?: return null
            val name = result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull()
            val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return ScanOutcome.Found(
                device = device,
                mac = mac,
                name = name,
                rssi = result.rssi,
                scanMs = elapsed,
                method = method,
            )
        }

        fun handle(result: ScanResult) {
            runCatching {
                val uuids = result.scanRecord?.serviceUuids
                val hasHid = uuids?.any { it.uuid == HID_SERVICE_UUID } == true
                if (hasHid) {
                    foundFrom(result, "hid_service")?.let { outcome.complete(it) }
                } else {
                    val first = foundFrom(result, "first_result") ?: return
                    firstRef.compareAndSet(null, first)
                }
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

        val parcel = BleUuids.toParcelUuid(HID_SERVICE_SHORT)
        val filters: List<ScanFilter> = if (parcel == null) {
            emptyList()
        } else {
            listOf(ScanFilter.Builder().setServiceUuid(parcel).build())
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
            .build()

        return try {
            scanner.startScan(filters, settings, callback)
            val early = withTimeoutOrNull(durationMs.toLong()) { outcome.await() }
            early ?: firstRef.get()
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    /* ------------------------------ GATT I/O ------------------------------- */

    private class HidGattCallback : BluetoothGattCallback() {
        val connectLatch = CountDownLatch(1)
        val discoverLatch = CountDownLatch(1)
        val connectState = AtomicInteger(-1)
        val connectStatus = AtomicInteger(-1)
        val discoverStatus = AtomicInteger(-1)

        @Volatile var disconnected = false
        @Volatile var disconnectListener: (() -> Unit)? = null
        @Volatile var notifyHandler: ((Int, ByteArray) -> Unit)? = null

        private val opGate = HidOpGate()

        private fun instanceIdOf(c: BluetoothGattCharacteristic?): Int =
            runCatching { c?.instanceId ?: -1 }.getOrDefault(-1)

        val opIdle: Boolean get() = opGate.isIdle

        /** pending 非空闲时返回 null（拒绝新操作，绝不覆盖旧归属）。 */
        fun beginCharRead(characteristic: BluetoothGattCharacteristic): HidOpGate.Handle? =
            opGate.begin(
                HidOpGate.Target(
                    kind = HidOpGate.OpKind.CHAR_READ,
                    charUuid = characteristic.uuid,
                    charInstanceId = instanceIdOf(characteristic),
                ),
            )

        fun beginDescRead(descriptor: BluetoothGattDescriptor): HidOpGate.Handle? =
            opGate.begin(
                HidOpGate.Target(
                    kind = HidOpGate.OpKind.DESC_READ,
                    descUuid = descriptor.uuid,
                    descCharInstanceId = instanceIdOf(descriptor.characteristic),
                ),
            )

        fun beginDescWrite(descriptor: BluetoothGattDescriptor): HidOpGate.Handle? =
            opGate.begin(
                HidOpGate.Target(
                    kind = HidOpGate.OpKind.DESC_WRITE,
                    descUuid = descriptor.uuid,
                    descCharInstanceId = instanceIdOf(descriptor.characteristic),
                ),
            )

        /** 发起 API 返回 false：底层不会有回调，安全释放 pending。 */
        fun notStarted(handle: HidOpGate.Handle) {
            opGate.notStarted(handle)
        }

        /** 等待超时：保留 pending 归属并标记 abandoned，迟到的回调只能完成该 handle。 */
        fun abandonPending(handle: HidOpGate.Handle) {
            opGate.abandon(handle)
        }

        private fun complete(
            kind: HidOpGate.OpKind,
            charUuid: UUID?,
            charInstanceId: Int,
            descUuid: UUID?,
            descCharInstanceId: Int,
            status: Int,
            value: ByteArray?,
        ) {
            opGate.complete(
                kind,
                charUuid,
                charInstanceId,
                descUuid,
                descCharInstanceId,
                status,
                value,
            )
        }

        private fun wakeAll() {
            connectLatch.countDown()
            discoverLatch.countDown()
            opGate.wakeAll()
        }

        private fun dispatchNotification(characteristic: BluetoothGattCharacteristic?, value: ByteArray?) {
            if (characteristic == null || value == null) return
            val id = runCatching { characteristic.instanceId }.getOrNull() ?: return
            notifyHandler?.invoke(id, value.copyOf())
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            connectState.set(newState)
            connectStatus.set(status)
            connectLatch.countDown()
            if (newState == BluetoothProfile.STATE_DISCONNECTED ||
                (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED)
            ) {
                disconnected = true
                wakeAll()
                runCatching { disconnectListener?.invoke() }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            discoverStatus.set(status)
            discoverLatch.countDown()
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            complete(
                HidOpGate.OpKind.CHAR_READ,
                characteristic.uuid,
                instanceIdOf(characteristic),
                null,
                -1,
                status,
                characteristic.value,
            )
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            complete(
                HidOpGate.OpKind.CHAR_READ,
                characteristic.uuid,
                instanceIdOf(characteristic),
                null,
                -1,
                status,
                value,
            )
        }

        override fun onDescriptorRead(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            complete(
                HidOpGate.OpKind.DESC_READ,
                null,
                -1,
                descriptor.uuid,
                instanceIdOf(descriptor.characteristic),
                status,
                descriptor.value,
            )
        }

        override fun onDescriptorRead(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
            value: ByteArray,
        ) {
            complete(
                HidOpGate.OpKind.DESC_READ,
                null,
                -1,
                descriptor.uuid,
                instanceIdOf(descriptor.characteristic),
                status,
                value,
            )
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            complete(
                HidOpGate.OpKind.DESC_WRITE,
                null,
                -1,
                descriptor.uuid,
                instanceIdOf(descriptor.characteristic),
                status,
                null,
            )
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            dispatchNotification(characteristic, characteristic.value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            dispatchNotification(characteristic, value)
        }
    }

    private suspend fun awaitLatch(latch: CountDownLatch, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (latch.count > 0L) delay(20)
            true
        } ?: false

    /** 等待单 pending 归属空闲；超时返回 false（调用方跳过该条操作，不复用 pending）。 */
    private suspend fun awaitOpIdle(cb: HidGattCallback, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!cb.opIdle) delay(10)
            true
        } ?: false

    private suspend fun readCharacteristicValue(
        gatt: BluetoothGatt,
        cb: HidGattCallback,
        characteristic: BluetoothGattCharacteristic,
        timeoutMs: Long = 6000L,
    ): ByteArray? {
        if (cb.disconnected) return null
        val handle = cb.beginCharRead(characteristic) ?: return null
        val started = runCatching { gatt.readCharacteristic(characteristic) }.getOrDefault(false)
        if (!started) {
            cb.notStarted(handle)
            return null
        }
        if (!awaitLatch(handle.latch, timeoutMs)) {
            cb.abandonPending(handle)
            return null
        }
        if (handle.status != BluetoothGatt.GATT_SUCCESS) return null
        return handle.value?.copyOf()
    }

    private suspend fun readDescriptorValue(
        gatt: BluetoothGatt,
        cb: HidGattCallback,
        descriptor: BluetoothGattDescriptor,
        timeoutMs: Long = 6000L,
    ): ByteArray? {
        if (cb.disconnected) return null
        val handle = cb.beginDescRead(descriptor) ?: return null
        val started = runCatching { gatt.readDescriptor(descriptor) }.getOrDefault(false)
        if (!started) {
            cb.notStarted(handle)
            return null
        }
        if (!awaitLatch(handle.latch, timeoutMs)) {
            cb.abandonPending(handle)
            return null
        }
        if (handle.status != BluetoothGatt.GATT_SUCCESS) return null
        return handle.value?.copyOf()
    }

    private suspend fun writeCccd(
        gatt: BluetoothGatt,
        cb: HidGattCallback,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
        timeoutMs: Long = 6000L,
    ): Boolean {
        if (cb.disconnected) return false
        val handle = cb.beginDescWrite(descriptor) ?: return false
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = value
                gatt.writeDescriptor(descriptor)
            }
        }.getOrDefault(false)
        if (!started) {
            cb.notStarted(handle)
            return false
        }
        if (!awaitLatch(handle.latch, timeoutMs)) {
            cb.abandonPending(handle)
            return false
        }
        return handle.status == BluetoothGatt.GATT_SUCCESS
    }

    private suspend fun readHidInfo(
        gatt: BluetoothGatt,
        cb: HidGattCallback,
        service: BluetoothGattService,
    ): JsonObject? {
        val ch = service.getCharacteristic(HID_INFO_UUID) ?: return null
        if (ch.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) return null
        val v = readCharacteristicValue(gatt, cb, ch) ?: return null
        if (v.size < 4) return null
        val bcd = (v[0].toInt() and 0xFF) or ((v[1].toInt() and 0xFF) shl 8)
        val country = v[2].toInt() and 0xFF
        val flags = v[3].toInt() and 0xFF
        return buildJsonObject {
            put("raw", HexValueCodec.hex(v))
            put("bcdHid", bcd)
            put("countryCode", country)
            put("flags", flags)
            put("remoteWake", (flags and 0x01) != 0)
            put("normallyConnectable", (flags and 0x02) != 0)
        }
    }

    private suspend fun readProtocolMode(
        gatt: BluetoothGatt,
        cb: HidGattCallback,
        service: BluetoothGattService,
    ): JsonObject? {
        val ch = service.getCharacteristic(PROTOCOL_MODE_UUID) ?: return null
        if (ch.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) return null
        val v = readCharacteristicValue(gatt, cb, ch) ?: return null
        if (v.isEmpty()) return null
        val value = v[0].toInt() and 0xFF
        val name = when (value) {
            0 -> "boot"
            1 -> "report"
            else -> "unknown"
        }
        return buildJsonObject {
            put("raw", HexValueCodec.hex(v))
            put("value", value)
            put("name", name)
        }
    }

    private data class Subscription(
        val char: BluetoothGattCharacteristic,
        val cccd: BluetoothGattDescriptor,
        /** -1 表示未知（缺少 Report Reference 0x2908 的 raw-only 订阅，不猜测）。 */
        val reportId: Int,
        val reportType: Int,
        val mode: String,
        val instanceId: Int,
        val isBoot: Boolean,
        val rawOnly: Boolean,
    )

    /**
     * 订阅一个 HID 报告特征：启用本地通知 -> 写 CCCD -> 成功加入 [subscriptions]。
     * 无论写 CCCD 是否成功，只要已经发起过写，就先把订阅记入 [attempted]，供 finally 串行反订阅。
     */
    private suspend fun subscribeHid(
        gatt: BluetoothGatt,
        cb: HidGattCallback,
        ch: BluetoothGattCharacteristic,
        reportId: Int,
        reportType: Int,
        rawOnly: Boolean,
        isBoot: Boolean,
        subscriptions: MutableList<Subscription>,
        attempted: MutableList<Subscription>,
        notes: MutableList<String>,
        label: String? = null,
    ): Boolean {
        val tag = label ?: if (reportId >= 0) "reportId=$reportId" else "raw 报告特征"
        val props = ch.properties
        val canNotify = props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        val canIndicate = props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        val mode = when {
            canNotify -> "notify"
            canIndicate -> "indicate"
            else -> {
                notes.add("$tag 不支持通知/指示，已跳过")
                return false
            }
        }
        val cccd = ch.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            notes.add("$tag 缺少 CCCD 0x2902，已跳过")
            return false
        }
        val localOk = runCatching { gatt.setCharacteristicNotification(ch, true) }.getOrDefault(false)
        if (!localOk) {
            notes.add("启用本地通知失败（$tag，setCharacteristicNotification=false）")
            return false
        }
        val sub = Subscription(
            char = ch,
            cccd = cccd,
            reportId = reportId,
            reportType = reportType,
            mode = mode,
            instanceId = ch.instanceId,
            isBoot = isBoot,
            rawOnly = rawOnly,
        )
        // 写 CCCD 一旦发起，设备侧可能已生效；先入 attempted，保证 finally 一定尝试反订阅。
        attempted.add(sub)
        val cccdValue = if (mode == "notify") CccdCodec.enable() else CccdCodec.indicate()
        val written = writeCccd(gatt, cb, cccd, cccdValue)
        if (!written) {
            notes.add("写 CCCD 失败或超时（$tag），未订阅该特征")
            runCatching { gatt.setCharacteristicNotification(ch, false) }
            return false
        }
        subscriptions.add(sub)
        return true
    }

    private data class RawNotification(
        val tMs: Long,
        val sub: Subscription,
        val bytes: ByteArray,
    )

    private suspend fun connectAndRead(
        device: BluetoothDevice,
        mac: String,
        deviceName: String?,
        rssi: Int?,
        scanMs: Int?,
        method: String,
        decodeArg: String,
        listenMs: Int,
        maxReports: Int,
    ): String {
        val cb = HidGattCallback()
        val gatt = runCatching {
            device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull() ?: return "ERROR: GATT 连接无法启动（设备可能仅支持经典蓝牙，或蓝牙栈忙）"

        val subscriptions = ArrayList<Subscription>()
        val attempted = ArrayList<Subscription>()
        val notes = ArrayList<String>()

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

            val service = gatt.getService(HID_SERVICE_UUID)
                ?: return "ERROR: 设备未暴露 HID 服务 0x1812"
            val serviceUuidShort = BleUuids.short(service.uuid.toString())

            var reportMapBytes: ByteArray? = null
            var layout: HidReportLayout? = null
            val reportMapChar = service.getCharacteristic(REPORT_MAP_UUID)
            if (reportMapChar == null) {
                notes.add("设备缺少 Report Map 0x2A4B 特征，解码退化为原始十六进制")
            } else if (reportMapChar.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) {
                notes.add("Report Map 0x2A4B 不可读，解码退化为原始十六进制")
            } else {
                val bytes = readCharacteristicValue(gatt, cb, reportMapChar)
                if (bytes == null) {
                    notes.add("读取 Report Map 0x2A4B 失败或超时，解码退化为原始十六进制")
                } else {
                    reportMapBytes = bytes
                    val parsed = HidReportLayout.parse(bytes)
                    if (parsed == null) {
                        notes.add("Report Map 0x2A4B 解析失败（${bytes.size} 字节），解码退化为原始十六进制")
                    } else {
                        layout = parsed
                    }
                }
            }

            val hidInfoJson = readHidInfo(gatt, cb, service)
            val protocolModeJson = readProtocolMode(gatt, cb, service)

            val reportChars = service.characteristics.filter { it.uuid == REPORT_UUID }
            val inputCandidates = ArrayList<Triple<BluetoothGattCharacteristic, Int, Int>>()
            val rawCandidates = ArrayList<BluetoothGattCharacteristic>()
            for (ch in reportChars) {
                val ref = ch.getDescriptor(REPORT_REFERENCE_UUID)
                if (ref == null) {
                    notes.add("Report 特征缺少 Report Reference 描述符 0x2908，按原始十六进制订阅（不猜测 reportId）")
                    rawCandidates.add(ch)
                    continue
                }
                val value = readDescriptorValue(gatt, cb, ref)
                if (value == null || value.size < 2) {
                    notes.add("读取 Report Reference 0x2908 失败或超时，按原始十六进制订阅（不猜测 reportId）")
                    rawCandidates.add(ch)
                    continue
                }
                val reportId = value[0].toInt() and 0xFF
                val reportType = value[1].toInt() and 0xFF
                if (reportType != HidReportLayout.REPORT_TYPE_INPUT) continue
                inputCandidates.add(Triple(ch, reportId, reportType))
            }

            for ((ch, reportId, reportType) in inputCandidates) {
                subscribeHid(
                    gatt = gatt,
                    cb = cb,
                    ch = ch,
                    reportId = reportId,
                    reportType = reportType,
                    rawOnly = false,
                    isBoot = false,
                    subscriptions = subscriptions,
                    attempted = attempted,
                    notes = notes,
                )
            }
            for (ch in rawCandidates) {
                subscribeHid(
                    gatt = gatt,
                    cb = cb,
                    ch = ch,
                    reportId = -1,
                    reportType = 0,
                    rawOnly = true,
                    isBoot = false,
                    subscriptions = subscriptions,
                    attempted = attempted,
                    notes = notes,
                )
            }

            var usingBoot = false
            if (subscriptions.isEmpty()) {
                val bootChar = service.getCharacteristic(BOOT_KEYBOARD_INPUT_UUID)
                if (bootChar != null) {
                    val ok = subscribeHid(
                        gatt = gatt,
                        cb = cb,
                        ch = bootChar,
                        reportId = 0,
                        reportType = HidReportLayout.REPORT_TYPE_INPUT,
                        rawOnly = false,
                        isBoot = true,
                        subscriptions = subscriptions,
                        attempted = attempted,
                        notes = notes,
                        label = "Boot 键盘输入 0x2A22",
                    )
                    if (ok) {
                        usingBoot = true
                        notes.add("使用 Boot 键盘输入 0x2A22 按 8 字节 Boot 报告解码")
                    }
                }
            }

            if (subscriptions.isEmpty()) {
                val detail = if (notes.isEmpty()) "" else "（${notes.joinToString("；")}）"
                return "ERROR: 未找到可订阅的 HID 输入报告特征$detail"
            }

            fun decodable(sub: Subscription): Boolean {
                if (sub.rawOnly) return false
                if (sub.isBoot) return true
                val l = layout ?: return false
                return !l.unsupportedInput(sub.reportId)
            }

            for (s in subscriptions) {
                if (s.rawOnly || s.isBoot) continue
                if (layout != null && layout.unsupportedInput(s.reportId)) {
                    notes.add("reportId=${s.reportId} 含当前解码器不支持的字段布局，按原始十六进制输出")
                }
            }

            val anyDecodable = subscriptions.any { decodable(it) }
            val decodeMode = when {
                decodeArg == "raw" -> "raw"
                anyDecodable -> "auto"
                else -> "auto→raw"
            }

            val subByInstance = HashMap<Int, Subscription>()
            for (s in subscriptions) subByInstance[s.instanceId] = s

            val stopSignal = CompletableDeferred<Unit>()
            val collector = HidNotificationCollector<RawNotification>(maxReports)
            val t0Ref = AtomicLong(0L)

            cb.disconnectListener = { stopSignal.complete(Unit) }
            cb.notifyHandler = { instanceId, bytes ->
                val sub = subByInstance[instanceId]
                if (sub != null) {
                    val tMs = (SystemClock.elapsedRealtime() - t0Ref.get()).coerceAtLeast(0L)
                    if (collector.offer(RawNotification(tMs, sub, bytes)) && collector.reachedLimit) {
                        stopSignal.complete(Unit)
                    }
                }
            }

            val t0 = SystemClock.elapsedRealtime()
            t0Ref.set(t0)
            collector.start()
            val deadline = t0 + listenMs
            while (!cb.disconnected && !stopSignal.isCompleted && SystemClock.elapsedRealtime() < deadline) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                withTimeoutOrNull(minOf(50L, remaining)) { stopSignal.await() }
            }

            val snapshot = collector.stopAndSnapshot()

            fun reportIdValue(sub: Subscription): JsonElement =
                if (sub.reportId >= 0) JsonPrimitive(sub.reportId) else JsonNull

            val events = ArrayList<JsonObject>()
            var parseErrors = 0
            val layoutStream = layout?.let { BleHidStream(it) }
            val bootStream = if (usingBoot) HidKeyboardStream() else null

            for (rec in snapshot) {
                val sub = rec.sub
                val rawHex = HexValueCodec.hex(rec.bytes)
                if (decodeArg == "raw" || !decodable(sub)) {
                    events.add(
                        buildJsonObject {
                            put("tMs", rec.tMs)
                            put("reportId", reportIdValue(sub))
                            put("charUuid", BleUuids.short(sub.char.uuid.toString()))
                            put("kind", "raw")
                            put("raw", rawHex)
                        },
                    )
                    continue
                }
                if (sub.isBoot) {
                    val sr = bootStream!!.accept(rec.bytes)
                    if (sr.invalid || sr.decoded == null) {
                        parseErrors++
                        events.add(
                            buildJsonObject {
                                put("tMs", rec.tMs)
                                put("reportId", reportIdValue(sub))
                                put("charUuid", BleUuids.short(sub.char.uuid.toString()))
                                put("kind", "other")
                                put("raw", rawHex)
                                put("invalid", true)
                            },
                        )
                    } else {
                        val d = sr.decoded
                        events.add(
                            buildJsonObject {
                                put("tMs", rec.tMs)
                                put("reportId", reportIdValue(sub))
                                put("charUuid", BleUuids.short(sub.char.uuid.toString()))
                                put("kind", "keyboard")
                                put("raw", rawHex)
                                put("modifiers", stringArray(d.modifiers))
                                put("keyCodes", intArray(d.keyCodes))
                                put("keyNames", stringArray(d.keys))
                                put("consumerUsages", intArray(emptyList()))
                                put("consumerNames", stringArray(emptyList()))
                                put("buttonBits", intArray(emptyList()))
                                put("rollover", d.rollover)
                                put("pressedKeys", intArray(sr.pressed))
                                put("releasedKeys", intArray(sr.released))
                                put("pressedConsumer", intArray(emptyList()))
                                put("releasedConsumer", intArray(emptyList()))
                                put("pressedButtons", intArray(emptyList()))
                                put("releasedButtons", intArray(emptyList()))
                            },
                        )
                    }
                    continue
                }
                val stream = layoutStream
                if (stream == null) {
                    events.add(
                        buildJsonObject {
                            put("tMs", rec.tMs)
                            put("reportId", reportIdValue(sub))
                            put("charUuid", BleUuids.short(sub.char.uuid.toString()))
                            put("kind", "raw")
                            put("raw", rawHex)
                        },
                    )
                    continue
                }
                val sr = stream.accept(sub.reportId, rec.bytes)
                if (sr.invalid || sr.decoded == null) {
                    parseErrors++
                    events.add(
                        buildJsonObject {
                            put("tMs", rec.tMs)
                            put("reportId", reportIdValue(sub))
                            put("charUuid", BleUuids.short(sub.char.uuid.toString()))
                            put("kind", "other")
                            put("raw", rawHex)
                            put("invalid", true)
                        },
                    )
                } else {
                    val d = sr.decoded
                    events.add(
                        buildJsonObject {
                            put("tMs", rec.tMs)
                            put("reportId", reportIdValue(sub))
                            put("charUuid", BleUuids.short(sub.char.uuid.toString()))
                            put("kind", d.kind.wire)
                            put("raw", rawHex)
                            put("modifiers", stringArray(d.modifiers))
                            put("keyCodes", intArray(d.keyCodes))
                            put("keyNames", stringArray(d.keyNames))
                            put("consumerUsages", intArray(d.consumerUsages))
                            put("consumerNames", stringArray(d.consumerUsages.map { HidReportDecoder.consumerName(it) }))
                            put("buttonBits", intArray(d.buttonBits))
                            put("rollover", d.rollover)
                            put("pressedKeys", intArray(sr.pressedKeys))
                            put("releasedKeys", intArray(sr.releasedKeys))
                            put("pressedConsumer", intArray(sr.pressedConsumer))
                            put("releasedConsumer", intArray(sr.releasedConsumer))
                            put("pressedButtons", intArray(sr.pressedButtons))
                            put("releasedButtons", intArray(sr.releasedButtons))
                        },
                    )
                }
            }

            val reportMapJson = buildJsonObject {
                put("bytes", reportMapBytes?.size ?: 0)
                put("parsed", layout != null)
                put("hasReportIds", layout?.hasReportIds ?: false)
                put("inputReportIds", intArray(layout?.inputReportIds ?: emptyList()))
                val kindMap = layout?.inputReportIds?.associate { it.toString() to layout.inputKind(it).wire } ?: emptyMap()
                put("inputKinds", JsonObject(kindMap.mapValues { JsonPrimitive(it.value) }))
            }
            val subscribedJson = JsonArray(
                subscriptions.map { s ->
                    buildJsonObject {
                        put("charUuid", BleUuids.short(s.char.uuid.toString()))
                        put("reportId", reportIdValue(s))
                        put("reportType", s.reportType)
                        put("mode", s.mode)
                        put("rawOnly", s.rawOnly)
                        if (s.isBoot) put("bootKeyboard", true)
                    }
                },
            )
            val guide: String? = if (snapshot.isEmpty()) GUIDE_NO_NOTIFY else null

            return buildJsonObject {
                put("status", "OK")
                put("device", buildJsonObject {
                    put("address", mac)
                    put("name", deviceName?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("rssi", rssi?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("method", method)
                })
                put("scanMs", scanMs?.let { JsonPrimitive(it) } ?: JsonNull)
                put("serviceUuid", serviceUuidShort)
                put("reportMap", reportMapJson)
                if (hidInfoJson != null) put("hidInfo", hidInfoJson)
                if (protocolModeJson != null) put("protocolMode", protocolModeJson)
                put("subscribed", subscribedJson)
                put("decodeMode", decodeMode)
                put("notificationCount", snapshot.size)
                put("events", JsonArray(events))
                put("parseErrors", parseErrors)
                put("notes", stringArray(notes))
                put("limits", stringArray(LIMITS))
                if (guide != null) put("guide", guide)
            }.toString()
        } finally {
            cb.notifyHandler = null
            cb.disconnectListener = null
            // 尽力反订阅：逐条串行写 CCCD 0x0000 并等回调（总预算 3s，单条等待/写入各 ≤800ms）。
            // 写之前先等 pending 归属空闲；仍 busy 就跳过该条 disable，绝不复用旧 pending，
            // 覆盖「已发起写但超时/未确认」的订阅（attempted），最后无条件 disconnect/close。
            runCatching {
                withContext(NonCancellable) {
                    withTimeoutOrNull(3000) {
                        for (s in attempted.reversed()) {
                            if (cb.disconnected) break
                            runCatching { gatt.setCharacteristicNotification(s.char, false) }
                            if (!awaitOpIdle(cb, 800)) continue
                            runCatching {
                                writeCccd(gatt, cb, s.cccd, CccdCodec.disable(), timeoutMs = 800)
                            }
                        }
                    }
                }
            }
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    private fun intArray(values: List<Int>): JsonArray =
        JsonArray(values.map { JsonPrimitive(it) })

    private fun stringArray(values: List<String>): JsonArray =
        JsonArray(values.map { JsonPrimitive(it) })

    private companion object {
        const val HID_SERVICE_SHORT = "1812"
        val HID_SERVICE_UUID: UUID = UUID.fromString("00001812-0000-1000-8000-00805f9b34fb")
        val REPORT_MAP_UUID: UUID = UUID.fromString("00002a4b-0000-1000-8000-00805f9b34fb")
        val REPORT_UUID: UUID = UUID.fromString("00002a4d-0000-1000-8000-00805f9b34fb")
        val REPORT_REFERENCE_UUID: UUID = UUID.fromString("00002908-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString(CccdCodec.UUID)
        val BOOT_KEYBOARD_INPUT_UUID: UUID = UUID.fromString("00002a22-0000-1000-8000-00805f9b34fb")
        val HID_INFO_UUID: UUID = UUID.fromString("00002a4a-0000-1000-8000-00805f9b34fb")
        val PROTOCOL_MODE_UUID: UUID = UUID.fromString("00002a4e-0000-1000-8000-00805f9b34fb")

        val LIMITS: List<String> = listOf(
            "仅能读取已广播 HID 服务 0x1812 或已知 address 且系统允许通知/指示的 BLE HID 设备；不主动调用配对/绑定 API",
            "多数 BLE 遥控器/自拍杆需先在系统蓝牙里配对/绑定；设备要求加密链路时未配对会订阅失败",
            "只读：只写订阅用 CCCD 0x2902，不写 Protocol Mode/HID Control Point/Output/Feature 报告，不切换 Boot 协议模式，不模拟按键",
            "Report Map 0x2A4B 缺失或解析失败、或 Report 特征缺少 Report Reference 0x2908 时退化为原始十六进制，不伪造解码结果",
            "字段布局超出支持范围（跨 Usage Page、未知/厂商页、无 Usage 字段、Button 数组或非 1 位 Button、非 8 位键盘数组）的 reportId 退化为原始十六进制并写入 notes；厂商私有报告格式与加密通道无法解码；不跨包重组分片报告",
            "监听窗口 listen_ms 与 max_reports 上限固定，窗口结束即断开；不落盘 KV",
        )

        const val GUIDE_NO_NOTIFY =
            "窗口内未收到 HID 输入报告：请确认设备已进入 HID 模式（多数遥控器需先在系统蓝牙里配对/绑定）、在 listen_ms 窗口内按下按键/拨动摇杆，并确认设备未被其他主机占用；部分遥控器使用加密通道或厂商私有报告，可能无法收到或解码通知"
    }
}
