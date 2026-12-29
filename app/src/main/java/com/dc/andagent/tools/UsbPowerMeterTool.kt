package com.dc.andagent.tools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.dc.andagent.bridge.PermissionBroker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * R162：RDTech UM24C/UM25C/UM34C USB 功率计只读采样工具（经典蓝牙 SPP）。
 * 只发送 0xF0 读取命令；不切换屏幕、不清空数据组、不改设置、不配对、不落盘。
 */
@SuppressLint("MissingPermission")
class UsbPowerMeterTool(private val context: Context, private val permissions: PermissionBroker) : Tool {
    override val name = "usb_power_meter"
    override val description = "读取 RDTech UM24C/UM25C/UM34C USB 功率计（经典蓝牙 SPP 连接，需先系统蓝牙配对，HC-05 类模块配对码 1234）：action=list（默认）列出已配对蓝牙设备并标出 UM 功率计候选；read 连接并采样 duration_ms 窗口，返回每次采样的电压/电流/功率/温度时间序列、min/max/avg 统计、采样积分估算能量 sampledEnergyMwh，以及最新一帧完整读数（型号、充电模式 chargingMode、D+/D- 电压、电阻、10 组容量 mAh/mWh、阈值记录 mAh/mWh/秒数/阈值/是否激活、息屏超时/背光/当前屏幕）。只发送 0xF0 读数据命令，不切换屏幕、不清空数据组、不改任何设置、不落盘、不配对；UM34C 校验和不匹配的帧被丢弃并计入 checksumErrors，UM24C/UM25C 末字节无校验；仅支持这三种型号，其它型号（如 TC66C）不解析。"
    override val parameters = schemaOf(
        "action" to strParam("list（默认）列出已配对蓝牙设备 | read 连接读取采样"),
        "mac" to strParam("read 可选：目标设备 MAC；省略时自动选择唯一已配对的 UM24C/UM25C/UM34C"),
        "duration_ms" to intParam("read 采样窗口毫秒，默认 5000，范围 1000-30000"),
        "interval_ms" to intParam("read 采样间隔毫秒，默认 1000，范围 500-5000"),
    )

    override suspend fun execute(args: JsonObject): String {
        if (Build.VERSION.SDK_INT >= 31 && !permissions.ensure(listOf(Manifest.permission.BLUETOOTH_CONNECT))) {
            return "ERROR: 缺少 BLUETOOTH_CONNECT 权限（拒绝或永久拒绝，可在系统设置开启）"
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) return "ERROR: 蓝牙未开启或设备不支持"
        return withContext(Dispatchers.IO) {
            runCatching {
                when ((args.strArg("action") ?: "list").lowercase()) {
                    "list" -> listAction(adapter)
                    "read" -> readAction(adapter, args)
                    else -> "ERROR: action 仅支持 list|read"
                }
            }.getOrElse { "ERROR: 读取失败：${it.message}" }
        }
    }

    private fun looksLikeUmMeter(name: String?): Boolean {
        val n = name?.trim()?.uppercase(Locale.ROOT) ?: return false
        return n.startsWith("UM24C") || n.startsWith("UM25C") || n.startsWith("UM34C")
    }

    private fun safeName(device: BluetoothDevice): String? =
        runCatching { device.name }.getOrNull()

    private fun listAction(adapter: BluetoothAdapter): String {
        val bonded = try {
            adapter.bondedDevices
        } catch (e: Exception) {
            return "ERROR: 读取已配对设备失败：${e.message ?: e.javaClass.simpleName}"
        }.orEmpty().sortedBy { it.address }
        val candidates = bonded.filter { looksLikeUmMeter(safeName(it)) }.map { it.address }
        return buildJsonObject {
            put("status", "OK")
            put("action", "list")
            putJsonArray("devices") {
                bonded.forEach { d ->
                    val name = safeName(d)
                    add(buildJsonObject {
                        put("mac", d.address)
                        put("name", name?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("looksLikeUmMeter", JsonPrimitive(looksLikeUmMeter(name)))
                    })
                }
            }
            putJsonArray("umCandidates") {
                candidates.forEach { add(JsonPrimitive(it)) }
            }
            if (candidates.isEmpty()) put("guide", UmMeterText.GUIDE_NO_DEVICE)
        }.toString()
    }

    private fun resolveDevice(adapter: BluetoothAdapter, args: JsonObject): Pair<BluetoothDevice?, String?> {
        val rawMac = args.strArg("mac")?.trim()?.uppercase(Locale.ROOT)
        if (rawMac != null) {
            if (!BluetoothAdapter.checkBluetoothAddress(rawMac)) return null to "ERROR: MAC 地址格式无效"
            val device = runCatching { adapter.getRemoteDevice(rawMac) }.getOrNull()
                ?: return null to "ERROR: 无法获取设备 $rawMac"
            return device to null
        }
        val candidates = try {
            adapter.bondedDevices
        } catch (e: Exception) {
            return null to "ERROR: 读取已配对设备失败：${e.message ?: e.javaClass.simpleName}"
        }.orEmpty()
            .filter { looksLikeUmMeter(safeName(it)) }
            .sortedBy { it.address }
        if (candidates.isEmpty()) {
            return null to "ERROR: 未找到已配对的 UM 功率计（${UmMeterText.GUIDE_NO_DEVICE}）"
        }
        if (candidates.size > 1) {
            val macs = candidates.map { it.address }.joinToString()
            return null to "ERROR: 找到多台 UM 功率计候选（$macs），请用 mac 指定"
        }
        return candidates.single() to null
    }

    private fun openSocket(device: BluetoothDevice): Pair<BluetoothSocket?, String?> {
        val socket = runCatching {
            device.createRfcommSocketToServiceRecord(UUID.fromString(SppCodec.DEFAULT_UUID))
        }.getOrElse {
            return null to "ERROR: SPP 连接失败：创建 RFCOMM socket 失败（${it.message ?: it.javaClass.simpleName}）"
        }
        val done = CountDownLatch(1)
        val err = AtomicReference<Throwable?>(null)
        Thread {
            try {
                socket.connect()
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; start() }
        // socket 所有权：创建后即由本函数负责，只有连接成功返回时才移交调用方；其余路径（超时/异常/中断/未连接）都在 finally 关闭。
        var handedOff = false
        try {
            if (!done.await(12, TimeUnit.SECONDS)) {
                return null to "ERROR: SPP 连接失败：连接超时（12s，已关闭 socket 以取消阻塞的 connect）"
            }
            val connectErr = err.get()
            if (connectErr != null) {
                return null to "ERROR: SPP 连接失败：${connectErr.message ?: connectErr.javaClass.simpleName}"
            }
            if (!runCatching { socket.isConnected }.getOrDefault(false)) {
                return null to "ERROR: SPP 连接失败：未连接（对端可能未开机/未开放该 UUID/拒绝配对）"
            }
            handedOff = true
            return socket to null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null to "ERROR: SPP 连接失败：等待连接时被中断（已关闭 socket）"
        } finally {
            if (!handedOff) runCatching { socket.close() }
        }
    }

    private fun readAction(adapter: BluetoothAdapter, args: JsonObject): String {
        val durationMs = (args.intArg("duration_ms") ?: 5000).coerceIn(1000, 30000)
        val intervalMs = (args.intArg("interval_ms") ?: 1000).coerceIn(500, 5000)
        val (device, derr) = resolveDevice(adapter, args)
        if (derr != null) return derr
        val target = device!!
        if (target.bondState != BluetoothDevice.BOND_BONDED) {
            return "ERROR: 设备未配对：${UmMeterText.GUIDE_NOT_BONDED}"
        }
        val (socket, serr) = openSocket(target)
        if (serr != null) return serr
        val sock = socket!!
        val framer = UmFramer()
        val samples = mutableListOf<Pair<Long, UmReading>>()
        var timeouts = 0
        var checksumErrors = 0
        var disconnected = false
        var disconnectedReason: String? = null
        val start = SystemClock.elapsedRealtime()
        val deadline = start + durationMs
        var nextPollAt = start
        var session: SppSession? = null
        try {
            val sess = SppSession(target.address, SocketSppTransport(sock))
            session = sess
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (now >= deadline) break
                val sleepUntil = minOf(nextPollAt, deadline)
                val sleepMs = sleepUntil - now
                if (sleepMs > 0) Thread.sleep(sleepMs)
                // 先看终态再看 deadline：窗口末段断连不能因为先命中断点判断而被报成 OK。
                if (sess.dead) {
                    disconnected = true
                    disconnectedReason = sess.deadReason
                    break
                }
                if (SystemClock.elapsedRealtime() >= deadline) break
                try {
                    sess.write(UmMeterCodec.READ_COMMAND)
                } catch (e: SppDisconnectedException) {
                    disconnected = true
                    disconnectedReason = e.reason
                    break
                } catch (e: Exception) {
                    // 对端刚断开、读线程尚未判死时写入异常直接透传 IOException：按断连处理，保留已有样本返回 PARTIAL。
                    disconnected = true
                    disconnectedReason = "write_error: ${e.message ?: e.javaClass.simpleName}"
                    break
                }
                val pollDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 1200L)
                var got: UmReading? = null
                while (true) {
                    val remain = pollDeadline - SystemClock.elapsedRealtime()
                    if (remain <= 0) break
                    // 先取 epoch 再查 dead：若断连发生在取 epoch 之前（wakeWaiters 已递增），dead 检查直接退出，不阻塞 poll。
                    val epoch = sess.queue.wakeEpoch()
                    if (sess.dead) {
                        disconnected = true
                        disconnectedReason = sess.deadReason
                        break
                    }
                    val chunk = sess.queue.poll(remain, epoch)
                    if (chunk == null) {
                        if (sess.dead) {
                            disconnected = true
                            disconnectedReason = sess.deadReason
                            break
                        }
                        continue
                    }
                    val results = framer.feed(chunk)
                    for (res in results) {
                        when (res) {
                            is UmMeterCodec.ParseResult.Ok -> {
                                if (got == null) {
                                    got = res.reading
                                    val atMs = SystemClock.elapsedRealtime() - start
                                    samples.add(atMs to res.reading)
                                }
                            }
                            is UmMeterCodec.ParseResult.Invalid -> {
                                checksumErrors++
                            }
                        }
                    }
                    if (got != null) break
                }
                if (disconnected) break
                if (got == null) timeouts++
                val after = SystemClock.elapsedRealtime()
                nextPollAt = maxOf(nextPollAt + intervalMs, after)
                if (sess.dead) {
                    disconnected = true
                    disconnectedReason = sess.deadReason
                    break
                }
            }
        } finally {
            runCatching { session?.close() }
            runCatching { sock.close() }
        }
        val elapsedMs = (SystemClock.elapsedRealtime() - start).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (samples.isEmpty()) {
            return "ERROR: 未收到 UM 功率计数据帧（timeouts=$timeouts checksumErrors=$checksumErrors disconnected=$disconnected）：${UmMeterText.GUIDE_NO_DATA}"
        }
        val stats = UmMeterStats.compute(samples)!!
        val latest = samples.last().second
        val partial = timeouts > 0 || checksumErrors > 0 || disconnected
        return buildJsonObject {
            put("status", if (partial) "PARTIAL" else "OK")
            put("action", "read")
            put("device", buildJsonObject {
                put("mac", target.address)
                put("name", safeName(target)?.let { JsonPrimitive(it) } ?: JsonNull)
            })
            put("model", latest.model)
            put("modelId", "0x%04x".format(Locale.ROOT, latest.modelId))
            put("durationMs", JsonPrimitive(durationMs))
            put("intervalMs", JsonPrimitive(intervalMs))
            put("elapsedMs", JsonPrimitive(elapsedMs))
            put("sampleCount", JsonPrimitive(samples.size))
            put("timeouts", JsonPrimitive(timeouts))
            put("checksumErrors", JsonPrimitive(checksumErrors))
            put("noiseBytesDropped", JsonPrimitive(framer.droppedNoiseBytes()))
            putJsonArray("samples") {
                samples.forEach { (atMs, r) ->
                    add(buildJsonObject {
                        put("atMs", JsonPrimitive(atMs))
                        put("voltage", JsonPrimitive(r.voltage))
                        put("current", JsonPrimitive(r.current))
                        put("power", JsonPrimitive(r.power))
                        put("temperatureC", JsonPrimitive(r.temperatureC))
                    })
                }
            }
            put("stats", UmMeterStats.statsJson(stats))
            put("latest", UmMeterCodec.readingJson(latest))
            putJsonArray("limits") {
                UmMeterText.LIMITS.forEach { add(JsonPrimitive(it)) }
            }
            if (partial) {
                val reasons = mutableListOf<String>()
                if (timeouts > 0) reasons.add("超时轮次 $timeouts")
                if (checksumErrors > 0) reasons.add("坏帧 $checksumErrors")
                if (disconnected) reasons.add("中途断连（${disconnectedReason ?: "unknown"}）")
                put("note", "采样窗口未完整：${reasons.joinToString("，")}")
            }
        }.toString()
    }
}
