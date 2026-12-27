package com.dc.andagent.tools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * R156：BLE 反跟踪扫描工具。
 * 单次只读扫描窗口，按公开广播签名识别追踪网络设备，不连接任何设备。
 *
 * 一致性：所有状态都在 [TrackerScanSession] 的同一把锁内更新与快照；
 * 窗口结束后先 stopScan 再 [TrackerScanSession.finish]，快照生成后迟到的回调一律被忽略。
 * 时间字段用 [SystemClock.elapsedRealtime] 单调时钟，形状为「扫描开始后相对毫秒」。
 */
@SuppressLint("MissingPermission")
class TrackerScanTool(private val context: Context, private val permissions: PermissionBroker) : Tool {
    override val name = "bt_tracker_scan"
    override val description = "扫描附近 BLE 广播并按公开签名识别追踪网络设备：Apple Find My/AirTag（0x004C 0x12 0x19，区分 AirTag 与第三方 Find My 配件并解出电量档位）、Samsung SmartTag（0xFD5A）/Find My Mobile（0xFD69）、Tile（0xFEED）、Chipolo（0xFE33）、PebbleBee（0xFA25）。返回按身份归并的 tracker 列表（kind/label/vendor/identity/sightings/bestRssi/lastRssi/最近 MAC 与名称）、unknownDevices 计数、limits 边界与空结果 guide。只反映本次扫描窗口内的现场广播，不判断是否正在被跟踪；Google Find My Device 网络（0xFEAA）未纳入以免与 Eddystone 误报。只读工具，不连接任何设备。"
    override val parameters = schemaOf("duration_ms" to intParam("扫描窗口毫秒，默认 8000，范围 1000-30000"))

    override suspend fun execute(args: JsonObject): String {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            // BLUETOOTH_CONNECT 用于 adapter.isEnabled() 与设备名称读取（Android 12+ 均需该权限）
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (!permissions.ensure(needed)) return "ERROR: 蓝牙扫描权限被拒绝"

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) return "ERROR: 蓝牙未开启或不支持 BLE"
        val scanner = adapter.bluetoothLeScanner ?: return "ERROR: 蓝牙未开启或不支持 BLE"

        val durationMs = (args.intArg("duration_ms") ?: 8000).coerceIn(1000, 30000)
        val session = TrackerScanSession()
        val failed = CompletableDeferred<Int>()
        val startMs = SystemClock.elapsedRealtime()

        fun handle(result: ScanResult) {
            val outcome = runCatching {
                val mac = runCatching { result.device.address }.getOrNull()
                val record = result.scanRecord
                var hit: TrackerHit? = null
                if (record != null) {
                    val manufacturers = ArrayList<Pair<Int, ByteArray>>()
                    val msd = record.manufacturerSpecificData
                    if (msd != null) {
                        for (i in 0 until msd.size()) {
                            val value = msd.valueAt(i)
                            if (value != null) manufacturers.add(msd.keyAt(i) to value)
                        }
                    }

                    val serviceData = LinkedHashMap<String, ByteArray>()
                    for ((uuid, value) in record.serviceData.orEmpty()) {
                        serviceData[uuid.toString()] = value.copyOf()
                    }

                    val serviceUuids = record.serviceUuids?.map { it.toString() } ?: emptyList()
                    hit = TrackerDetectRules.classify(manufacturers, serviceData, serviceUuids)
                }
                val name = record?.deviceName ?: runCatching { result.device.name }.getOrNull()
                // 未命中签名的广播也要传 mac（hit=null），devicesSeen/unknownDevices 才准确
                session.accept(mac, hit, result.rssi, SystemClock.elapsedRealtime() - startMs, name)
            }
            if (outcome.isFailure) session.noteHandlerError()
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handle(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { handle(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                failed.complete(errorCode)
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
            .build()

        return try {
            scanner.startScan(emptyList<ScanFilter>(), settings, callback)
            // 扫描失败立即结束，不等满一个窗口
            val errorCode = withTimeoutOrNull(durationMs.toLong()) { failed.await() }
            runCatching { scanner.stopScan(callback) }
            if (errorCode != null) {
                "ERROR: BLE 扫描失败，代码 $errorCode"
            } else {
                // scannedMs 用实测单调时长（含 startScan 注册开销），保证 lastSeenMs ≤ scannedMs
                val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                session.finish(elapsedMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "ERROR: BLE 扫描失败：${e.message}"
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }
}
