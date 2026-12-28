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
 * R160：BLE 环境传感器广播解码工具（BTHome v2，服务数据 UUID 0xFCD2）。
 * 单次只读扫描窗口，解码明文 BTHome v2 读数，不连接、不配对、不写任何 GATT 特征。
 *
 * 一致性：所有状态都在 [BtEnvSession] 的同一把锁内更新与快照；
 * 窗口结束后先 stopScan 再 [BtEnvSession.finish]，快照生成后迟到的回调一律被忽略。
 * 时间字段用 [SystemClock.elapsedRealtime] 单调时钟，形状为「扫描开始后相对毫秒」。
 */
@SuppressLint("MissingPermission")
class BtEnvTool(private val context: Context, private val permissions: PermissionBroker) : Tool {
    override val name = "bt_env_scan"
    override val description = "扫描附近 BLE 广播并解码 BTHome v2 环境传感器读数（服务数据 UUID 0xFCD2）：温度、湿度、气压、CO2、TVOC、PM2.5/PM10、光照、电压、电流、功率、能量、开关量与按键事件等。返回按 MAC 归并的设备与最新读数、duplicates 计数、limits 边界与空结果 guide。只解码 BTHome v2 明文广播，加密广告（bit0=1）无法解密；BTHome v1 与小米 MiBeacon（0xFE95，需绑定密钥）/青屏（0xFDCD）等私有格式未纳入；未知 object id 按规格停止解析后续对象。只读工具，不连接、不配对、不写任何 GATT 特征。"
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
        val session = BtEnvSession()
        val failed = CompletableDeferred<Int>()
        val startMs = SystemClock.elapsedRealtime()

        fun handle(result: ScanResult) {
            val outcome = runCatching {
                val mac = runCatching { result.device.address }.getOrNull()
                val record = result.scanRecord
                var parsed: BthomeResult? = null
                if (record != null) {
                    for ((uuid, value) in record.serviceData.orEmpty()) {
                        if (TrackerDetectRules.uuid16(uuid.toString()) == "fcd2") {
                            parsed = BthomeCodec.parse(value.copyOf())
                            break
                        }
                    }
                }
                val name = record?.deviceName ?: runCatching { result.device.name }.getOrNull()
                session.accept(mac, name, result.rssi, SystemClock.elapsedRealtime() - startMs, parsed)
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
