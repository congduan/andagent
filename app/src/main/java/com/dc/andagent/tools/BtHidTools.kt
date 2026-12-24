package com.dc.andagent.tools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R122 — 蓝牙 HID 设备模式（bt_hid_register / bt_hid_send / bt_hid_unregister）。
 *
 * Android 9 / API 28+ 的 [BluetoothHidDevice]（BluetoothProfile.HID_DEVICE）让本机对外
 * 声明为 HID 设备：registerApp 提交 SDP 记录 + 报告描述符 → 目标机在系统蓝牙里主动
 * 连接本机 HID 服务 → sendReport 经 interrupt channel 注入报告。普通应用可用、无需新增
 * 权限（本仓已声明 BLUETOOTH/BLUETOOTH_ADMIN/BLUETOOTH_CONNECT）。
 *
 * 协议事实（javap android-34/android.jar + 官方 javadoc + AOSP CtsVerifier
 * HidDeviceActivity 实证，见 /tmp/andagent-r122-progress.md）：
 *  - `BluetoothHidDevice.Callback`（简报写 AppCallback，实际类名是 Callback）。
 *  - `registerApp(sdp, inQos, outQos, Executor, Callback)`；`BluetoothHidDeviceAppSdpSettings`
 *    在 compileSdk 34 只有 5 参构造 `(name, description, provider, subclass, byte[] descriptors)`，
 *    **没有公开 Builder**；`BluetoothHidDeviceAppQosSettings` 为 6 参构造。
 *  - `sendReport(device, id, data)` 的 id 是描述符里的 Report ID，data 不含 Report ID 字节。
 *  - registerApp 的返回值只代表请求被接受，真实注册状态由 Callback.onAppStatusChanged 跟踪；
 *    unregisterApp 同理。
 *
 * API<28：直接在 [BtHidTool.execute] 返回明确的 unsupported，不触碰任何 API 28 类。
 */
val BT_HID_TOOLS = listOf("bt_hid_register", "bt_hid_status", "bt_hid_send", "bt_hid_unregister")

/**
 * 三个工具实例共享的进程内单例。字段刻意只用低版本就存在的类型（BluetoothProfile /
 * BluetoothAdapter / BluetoothDevice），避免 API 26/27 加载本类时解析到 API 28 的
 * BluetoothHidDevice；真实 proxy 在 [@SuppressLint("NewApi")] 的运行时层里按需向下转型。
 */
object BtHidRegistry {
    @Volatile var proxy: BluetoothProfile? = null
    @Volatile var adapter: BluetoothAdapter? = null
    @Volatile var mode: String = "combo"
    @Volatile var sdpName: String = "AndAgent HID"
    @Volatile var registered: Boolean = false
    /** 代际计数器：register/release/unregister 每轮先自增，让上一轮提交给蓝牙栈的
     *  listener/callback 闭包凭 gen != generation 自行失效（Codex review 必修 3）。
     *  普通 volatile 字段即可，保持纯 JVM 可单测、不依赖 Android 原子类型。 */
    @Volatile var generation: Long = 0L

    private val connected = LinkedHashMap<String, BluetoothDevice>()
    private val stateMonitor = Object()
    /** R152f（review 必修 1）：当前阻塞在 awaitProxy 内的等待者数量（受 stateMonitor 保护），
     *  供纯 JVM 单测确定性确认等待者已进入等待，替代脆弱固定 sleep。 */
    private var waiterCount = 0

    /**
     * R152d：proxy/registered 写入统一走这里并 notifyAll，让锁外 [awaitProxy] 的等待方
     * 被唤醒（wait/notify 非轮询）。保持纯 JVM 可测、只用 java.util 并发。
     */
    fun bindProxy(p: BluetoothProfile?) {
        synchronized(stateMonitor) {
            proxy = p
            stateMonitor.notifyAll()
        }
    }

    fun markRegistered(v: Boolean) {
        synchronized(stateMonitor) {
            registered = v
            stateMonitor.notifyAll()
        }
    }

    /** R152f（review 必修 1）：当前等待者数量快照。 */
    internal fun proxyWaiterCount(): Int = synchronized(stateMonitor) { waiterCount }

    /**
     * 锁外阻塞等待 proxy 就绪（wait/notify，非轮询）；超时返回 null。
     * R152f（review 必修 1）：可选 token 为调用方入口代际；代际自增（unregister/register）
     * 后循环条件立即失效，不再空等 20s。等待分段上限 50ms 仅作代际兜底复查，正常仍由
     * bindProxy/markRegistered 的 notifyAll 即时唤醒。
     */
    fun awaitProxy(timeoutMs: Long, token: Long = -1L): BluetoothProfile? {
        synchronized(stateMonitor) {
            if (proxy != null || timeoutMs <= 0) return proxy
            if (token >= 0 && BtHidRegistry.generation != token) return proxy
            val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
            waiterCount++
            try {
                while (proxy == null && (token < 0 || BtHidRegistry.generation == token)) {
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0) break
                    // 分段等待：不改变 notify 语义，但代际变化即使未伴随 notify 也能及时退出。
                    val sliceNanos = minOf(remainingNanos, 50_000_000L)
                    val waitMs = sliceNanos / 1_000_000L
                    val waitNs = (sliceNanos % 1_000_000L).toInt()
                    if (waitMs <= 0 && waitNs <= 0) break
                    try {
                        stateMonitor.wait(waitMs, waitNs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return proxy
                    }
                }
            } finally {
                waiterCount--
            }
            return proxy
        }
    }

    @Synchronized fun onConnected(d: BluetoothDevice) { connected[d.address.uppercase()] = d }

    @Synchronized fun onDisconnected(d: BluetoothDevice) { connected.remove(d.address.uppercase()) }

    @Synchronized fun clear() { connected.clear() }

    @Synchronized fun snapshot(): List<BluetoothDevice> = connected.values.toList()

    /** MAC 精确匹配优先，其次名称模糊匹配；纯查找，不改全局表。 */
    fun resolveIn(devices: List<BluetoothDevice>, ref: String): BluetoothDevice? {
        val key = ref.trim()
        if (BluetoothAdapter.checkBluetoothAddress(key)) {
            devices.firstOrNull { it.address.equals(key, ignoreCase = true) }?.let { return it }
        }
        return devices.firstOrNull { (it.name ?: "").contains(key, ignoreCase = true) }
            ?: devices.firstOrNull { it.address.equals(key, ignoreCase = true) }
    }

    /** MAC 精确匹配或名称模糊匹配；只在本机已连接的 HID host 里找。 */
    @Synchronized fun resolve(ref: String): BluetoothDevice? = resolveIn(connected.values.toList(), ref)
}

@SuppressLint("MissingPermission", "NewApi")
class BtHidTool(private val context: Context, override val name: String) : Tool {

    override val description: String = when (name) {
        "bt_hid_register" ->
            "把本机注册为蓝牙 HID 设备（Android 9 / API 28+ 的 BluetoothHidDevice），让已配对的电脑/手机/平板把本机识别为键盘、鼠标或键鼠组合。name 是蓝牙 SDP 里显示的设备名；mode=keyboard|mouse|combo 决定报告描述符（键盘 8 字节 boot protocol 报告 + 鼠标 3 键/相对位移/滚轮，combo 用 Report ID 1/2 区分）。注册成功只代表 SDP 服务就绪，目标设备仍需在系统蓝牙里主动连接本机的 HID 服务（Android 作为 HID device 通常由对端发起连接）；未连接时 bt_hid_send 会明确报错。API<28 返回 unsupported。用 bt_hid_unregister 注销恢复本机 HID host 角色。"
        "bt_hid_send" ->
            "向已连接本机 HID 服务的目标设备注入输入报告（BluetoothHidDevice.sendReport）。target 填已配对设备的 MAC 或名称（模糊匹配）；type=key|key_down|key_up|text|mouse_move|mouse_click：key 按下后立即释放，key_down/key_up 分离按下与释放（key_up 发全零释放报告），text 逐字符按 HID Usage ID 键入（仅 ASCII，中文/emoji 会被拒绝），mouse_move 用相对位移 dx/dy(-127..127) 与 wheel，mouse_click=按键按下+释放两次报告。keycode 是 HID Keyboard/Keypad Usage ID（0x04-0xDF，如 a=0x04、Enter=0x28、方向键 0x4F-0x52、F1-F12=0x3A-0x45，报告字段 1 字节 0..255）；modifiers 为逗号分隔 ctrl/shift/alt/gui（及 rctrl/rshift/ralt/rgui 右修饰键）。发送前检查 getConnectionState/getConnectedDevices，未连接返回明确错误，不虚报成功。iOS/Windows/macOS 对 combo 报告兼容性不一，连上但无输入时可在对端蓝牙设置里选择「输入设备」用途。破坏性：改变目标设备输入状态。"
        "bt_hid_unregister" ->
            "注销本机蓝牙 HID 设备注册（BluetoothHidDevice.unregisterApp），断开当前 HID 连接并恢复本机 HID host 角色。未注册时如实说明。"
        "bt_hid_status" ->
            "查询蓝牙 HID 设备当前状态：proxy 绑定、SDP 注册（onAppStatusChanged 确认）、模式、已连接的 HID host 列表。bt_hid_register 返回「注册中」后用本工具确认结果。无参数。"
        else -> "蓝牙 HID 设备工具"
    }

    override val parameters = when (name) {
        "bt_hid_register" -> schemaOf(
            "name" to strParam("SDP 设备名（显示在目标机蓝牙列表），默认 AndAgent HID"),
            "mode" to strParam("keyboard|mouse|combo，默认 combo"),
        )
        "bt_hid_send" -> schemaOf(
            "target" to strParam("已配对目标设备的 MAC 或名称（模糊匹配）"),
            "type" to strParam("key|key_down|key_up|text|mouse_move|mouse_click"),
            "keycode" to intParam("HID Keyboard/Keypad Usage ID（0..255，见描述）"),
            "modifiers" to strParam("逗号分隔修饰键 ctrl|shift|alt|gui|rctrl|rshift|ralt|rgui"),
            "text" to strParam("type=text 的 ASCII 文本（非 ASCII/中文拒绝）"),
            "dx" to intParam("mouse_move 的 X 相对位移 -127..127（默认 0）"),
            "dy" to intParam("mouse_move 的 Y 相对位移 -127..127（默认 0）"),
            "wheel" to intParam("mouse_move 的滚轮增量 -127..127（默认 0）"),
            "button" to strParam("mouse_click 的按键 left|right|middle（默认 left）"),
            required = listOf("target", "type"),
        )
        "bt_hid_unregister" -> schemaOf()
        "bt_hid_status" -> schemaOf()
        else -> schemaOf()
    }

    override val destructive: Boolean = name == "bt_hid_send"

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 28) {
            return@withContext "ERROR: 蓝牙 HID 设备模式不支持（BluetoothHidDevice 需 Android 9 / API 28+，本机 API ${Build.VERSION.SDK_INT}）"
        }
        runCatching { BtHidRuntime.execute(context, name, args) }
            .getOrElse { "ERROR: ${it.message ?: it.javaClass.simpleName}" }
    }
}

/** 所有 API 28 框架调用集中在此，只在 SDK_INT>=28 时被加载/执行。 */
@SuppressLint("MissingPermission", "NewApi")
private object BtHidRuntime {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    /** R152h（review 必修 1）：长等待的后台绑定/发布任务独占线程——绝不能与 registerApp 回调共用
     *  同一单线程 executor，否则任务阻塞等待 lifecycleLock 时会把回调排在身后，
     *  持锁等 onAppStatusChanged 的一方（ensureSubmitted）就会被阻塞到假超时。 */
    private val bindingExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "andagent-hid-binding").apply { isDaemon = true }
    }
    // 用 Any? 持有回调强引用（callbackRef 与 callback 的类型都不进公共签名）。真正的
    // API 26/27 隔离边界是 BtHidTool.execute 的 SDK_INT>=28 检查——检查通过才进入本 object。
    @Volatile private var callbackRef: Any? = null

    /** R135：proxy 晚到场景的待提交参数（bt_hid_status/send 惰性触发真正提交）。 */
    private data class PendingSubmit(
        val hid: android.bluetooth.BluetoothHidDevice,
        val adapter: android.bluetooth.BluetoothAdapter,
        val sdpName: String,
        val mode: String,
        val descriptor: ByteArray,
        val gen: Long,
    )
    @Volatile private var pendingSubmit: PendingSubmit? = null
    /** R152e（review 必修 3）：register 返回 PENDING 后、后台任务尚未拿到 proxy 的窗口内
     *  pendingSubmit 仍为 null；记下「正在绑定」的代际号，send 据此决定是否等待 proxy。
     *  R152g（review 必修 2）：改为 AtomicLong，后台任务 finally 可无锁 CAS 清理，不再抢
     *  lifecycleLock（否则会与持锁等待 onAppStatusChanged 的一方形成等待环）。 */
    private val bindingGen = java.util.concurrent.atomic.AtomicLong(-1L)

    /**
     * R135：确保 pendingSubmit 已真正提交 registerApp（惰性触发）。提交后等
     * onAppStatusChanged 确认（短等待），成功返回 null，失败返回错误文案。
     */
    private fun ensureSubmitted(): String? {
        val pending = pendingSubmit ?: return null
        // R152f（review 必修 1）：旧轮 pending 不得被再次提交——代际已变或 proxy 已易主即作废。
        if (pending.gen != BtHidRegistry.generation || pending.hid !== BtHidRegistry.proxy) {
            pendingSubmit = null
            return "ERROR: HID 注册轮次已变更（并发 register/unregister），旧提交已作废；请重新 bt_hid_register"
        }
        if (BtHidRegistry.registered) { pendingSubmit = null; return null }
        val sdp = BluetoothHidDeviceAppSdpSettings(
            pending.sdpName,
            "AndAgent Bluetooth HID (${pending.mode})",
            "AndAgent",
            when (pending.mode) {
                "keyboard" -> BluetoothHidDevice.SUBCLASS1_KEYBOARD
                "mouse" -> BluetoothHidDevice.SUBCLASS1_MOUSE
                else -> BluetoothHidDevice.SUBCLASS1_COMBO
            },
            pending.descriptor,
        )
        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 11250, BluetoothHidDeviceAppQosSettings.MAX,
        )
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val cb = object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: android.bluetooth.BluetoothDevice?, registered: Boolean) {
                if (pending.gen != BtHidRegistry.generation) return
                ok.set(registered)
                BtHidRegistry.markRegistered(registered)
                latch.countDown()
            }
            override fun onConnectionStateChanged(device: android.bluetooth.BluetoothDevice?, state: Int) {
                if (pending.gen != BtHidRegistry.generation) return
                if (device == null) return
                if (state == BluetoothProfile.STATE_CONNECTED) BtHidRegistry.onConnected(device)
                else if (state == BluetoothProfile.STATE_DISCONNECTED) BtHidRegistry.onDisconnected(device)
            }
            override fun onVirtualCableUnplug(device: android.bluetooth.BluetoothDevice?) {
                if (pending.gen != BtHidRegistry.generation) return
                device?.let { BtHidRegistry.onDisconnected(it) }
            }
            // R152d：PENDING 窗口内 host 可能发 GET_REPORT，此前匿名回调缺此方法无人应答。
            override fun onGetReport(device: android.bluetooth.BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
                if (pending.gen != BtHidRegistry.generation) return
                if (device == null) return
                runCatching {
                    when (BtHidCodec.getReportAction(pending.mode, type, id.toInt())) {
                        BtHidCodec.GetReportAction.REPLY_KEYBOARD ->
                            pending.hid.replyReport(device, type, id, BtHidCodec.keyboardReport())
                        BtHidCodec.GetReportAction.REPLY_MOUSE ->
                            pending.hid.replyReport(device, type, id, BtHidCodec.mouseReport())
                        BtHidCodec.GetReportAction.ERROR_UNSUPPORTED ->
                            pending.hid.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                    }
                }
            }
        }
        val accepted = runCatching { pending.hid.registerApp(sdp, null, qos, executor, cb) }.getOrDefault(false)
        if (!accepted) {
            pendingSubmit = null
            return "registerApp 被系统拒绝（蓝牙栈未就绪或 HID device 角色被占用）"
        }
        latch.await(8, TimeUnit.SECONDS)
        if (!ok.get()) {
            return "registerApp 已提交但系统尚未确认（onAppStatusChanged 未到）；稍后再 bt_hid_status 查询"
        }
        pendingSubmit = null
        callbackRef = cb
        return null
    }

    /** 本轮局部 proxy holder（必修 4）：listener.onServiceConnected 即便在 register
     *  超时返回后仍把迟到的 proxy 写进来，由迟到回调凭代际检查自行 close。 */
    private class ProxyHolder {
        @Volatile var proxy: BluetoothProfile? = null
    }

    private val lifecycleLock = Object()

    /** R152e（review 必修 1）：一次 bt_hid_send 的多条报告（按下+释放、逐字符）必须连续发出，
     *  否则两个并发 send 会交错成 A按下 B按下 A释放 B释放。等待 proxy 不持此锁。 */
    private val sendLock = Any()
    // 锁序：sendLock → lifecycleLock → stateMonitor；register/status/unregister 只拿
    // lifecycleLock → stateMonitor，无反向嵌套，不会死锁。

    fun execute(context: Context, name: String, args: JsonObject): String {
        // R152d：bt_hid_send 不进外层锁——它内部要锁外等 proxy（最长 20s），若整体持锁会
        // 阻塞同期 bt_hid_status/bt_hid_unregister 响应。其余三工具仍在外层锁内。
        if (name == "bt_hid_send") return send(args)
        return synchronized(lifecycleLock) {
            when (name) {
                "bt_hid_register" -> register(context, args)
                "bt_hid_status" -> status()
                "bt_hid_unregister" -> unregister()
                else -> "ERROR: 未知工具 $name"
            }
        }
    }

    private fun permissionError(context: Context): String? =
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) "ERROR: 缺少 BLUETOOTH_CONNECT 权限（拒绝或永久拒绝，可在系统设置开启）"
        else null

    /* --------------------------- proxy 生命周期 --------------------------- */

    /** 自增代际：register/release/unregister 每轮先自增，使旧轮次已提交给蓝牙栈的
     *  listener/callback 闭包因 gen != generation 自行失效（Codex review 必修 3）。*/
    private fun bumpGeneration() {
        BtHidRegistry.generation = BtHidRegistry.generation + 1
    }

    /** 复位全局状态（不 close proxy）。 */
    private fun resetState() {
        callbackRef = null
        // R152f（review 必修 1）：复位时一并丢弃待提交参数，避免旧轮 pending 残留。
        pendingSubmit = null
        bindingGen.set(-1L)
        BtHidRegistry.markRegistered(false)
        BtHidRegistry.bindProxy(null)
        BtHidRegistry.clear()
    }

    /** 放弃本轮：自增代际让本轮迟到回调失效 + 复位全局状态。本轮 proxy 的 close 由调用方
     *  用局部 adapter 显式完成（必修 4b），绝不经过 BtHidRegistry.adapter。 */
    private fun abandonRound() {
        bumpGeneration()
        resetState()
    }

    /**
     * 统一释放上一轮：先自增代际使旧回调失效，再 unregisterApp + closeProfileProxy
     * （用 registry 里上一轮合法的 adapter/proxy）+ 复位。用于重复 register 前置清理与
     * unregister 收尾；register 本轮的失败路径一律不走这里（必修 4b，改由局部 adapter 关闭）。
     */
    private fun releaseHidProxy() {
        bumpGeneration()
        val hid = BtHidRegistry.proxy as? BluetoothHidDevice
        if (hid != null) {
            runCatching { hid.unregisterApp() }
            BtHidRegistry.adapter?.let {
                runCatching { it.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
            }
        }
        resetState()
    }

    /* ------------------------------ register ------------------------------ */

    private fun register(context: Context, args: JsonObject): String {
        val mode = (args.strArg("mode") ?: "combo").lowercase()
        if (mode !in setOf("keyboard", "mouse", "combo")) return "ERROR: mode 仅支持 keyboard|mouse|combo"
        val sdpName = args.strArg("name") ?: "AndAgent HID"
        permissionError(context)?.let { return it }

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return "ERROR: 蓝牙不可用（无蓝牙硬件）"
        if (!adapter.isEnabled) return "ERROR: 蓝牙未开启，请先在系统设置中开启蓝牙"

        val descriptor = BtHidCodec.descriptorFor(mode)
            ?: return "ERROR: 未找到模式 $mode 的报告描述符"
        if (!BtHidCodec.descriptorWellFormed(descriptor)) return "ERROR: 报告描述符自检失败"

        // 重复注册：先注销旧应用注册、归还旧 proxy（HID device 角色全局唯一）。
        // releaseHidProxy 内部先自增代际，使上一轮提交给蓝牙栈的 listener/callback 全部
        // 失效（必修 3）；这里关闭的是 registry 里上一轮合法的 adapter/proxy。
        releaseHidProxy()

        // 本轮代际：releaseHidProxy 自增过，取当前值；listener 与 callback 都捕获它，
        // 回调首行 gen != generation 即自行失效（必修 3）。
        val gen = BtHidRegistry.generation

        // 本轮局部 holder（必修 4）：listener.onServiceConnected 即便在 register 超时返回后
        // 仍把迟到的 proxy 写进来；配合代际检查由迟到回调自行 close，杜绝 Binder 泄漏。
        val holder = ProxyHolder()
        val proxyLatch = CountDownLatch(1)
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(type: Int, proxy: BluetoothProfile) {
                if (type != BluetoothProfile.HID_DEVICE) return
                holder.proxy = proxy
                if (gen != BtHidRegistry.generation) {
                    // 本轮已作废（超时/失败/新一轮）：迟到 proxy 无人使用，用本轮局部 adapter
                    // 自行 close，杜绝泄漏（必修 4c）。
                    runCatching { adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy) }
                    return
                }
                proxyLatch.countDown()
            }

            override fun onServiceDisconnected(type: Int) {
                if (gen != BtHidRegistry.generation) return   // 迟到回调不碰新一轮状态（必修 3）
                if (type == BluetoothProfile.HID_DEVICE) {
                    BtHidRegistry.bindProxy(null)
                    BtHidRegistry.markRegistered(false)
                    BtHidRegistry.clear()
                }
            }
        }
        val requested = runCatching {
            adapter.getProfileProxy(context, listener, BluetoothProfile.HID_DEVICE)
        }.getOrDefault(false)
        if (!requested) {
            abandonRound()
            // R132：区分失败路径。requested=false = 蓝牙栈同步拒绝（ROM 未实现/禁用
            // HID device 角色——ColorOS/HyperOS 部分版本对第三方 app 白名单限制，
            // 社区有 OPPO/华为系 ROM 同报反馈）。
            return "ERROR: 系统蓝牙栈拒绝 HID_DEVICE profile 申请（本机 ROM 可能禁用了第三方 HID device 角色，如 ColorOS/EMUI 部分版本有白名单限制）；可尝试重启蓝牙后重试，若仍失败则本机无法充当 HID 设备"
        }
        // R134：6s 超时对 Android 14+ 的模块化蓝牙栈偏紧（服务懒加载 + 后台限制
        // 后首次绑定常超 6s，Android 17/ColorOS 真机实证）。放宽到 15s。
        // R135 混合异步：蓝牙栈绑定慢（Android 14+ 懒加载/后台限流，真机 30s+ 案例）
        // 不再算失败。绑定完成前返回 PENDING；后台任务等 proxy 到达后自动完成注册。
        // listener 保持存活（gen 不作废），迟到回调会写入 holder 并触发后台提交。
        if (!proxyLatch.await(3, TimeUnit.SECONDS) && holder.proxy == null) {
            bindingGen.set(gen)
            bindingExecutor.execute {
                try {
                    // 后台等绑定完成（最长 60s；getProfileProxy 慢但几乎总会到）。
                    // proxy 到达：写入 registry + 记录待提交参数；registerApp 的实际提交
                    // 由 bt_hid_status/bt_hid_send 的惰性检查触发（见 ensureSubmitted()）。
                    val got = proxyLatch.await(60, TimeUnit.SECONDS)
                    if (!got) return@execute
                    // R152f（review 必修 1）：全部发布放进 lifecycleLock 并在锁内复核代际，
                    // 防止发布途中并发 unregister/register 后写回旧值或覆盖新一轮 proxy。
                    // 写入顺序：pendingSubmit → adapter/mode/sdpName → 最后 bindProxy。
                    synchronized(lifecycleLock) {
                        if (gen != BtHidRegistry.generation) return@execute
                        val hidLate = holder.proxy as? BluetoothHidDevice ?: return@execute
                        runCatching { hidLate.getConnectedDevices().forEach { BtHidRegistry.onConnected(it) } }
                        // R152d：先登记待提交参数再发布 proxy——awaitProxy 的等待方被唤醒后
                        // 立刻能观察到 pendingSubmit，不会出现「proxy 已到但 pending 还空」的窗口。
                        pendingSubmit = PendingSubmit(hidLate, adapter, sdpName, mode, descriptor, gen)
                        BtHidRegistry.adapter = adapter
                        BtHidRegistry.mode = mode
                        BtHidRegistry.sdpName = sdpName
                        // R152g（review 必修 2）：成功路径在锁内清理绑定代际，锁外 finally 无需再抢锁。
                        bindingGen.set(-1L)
                        BtHidRegistry.bindProxy(hidLate)
                    }
                } finally {
                    // R152g（review 必修 2）：成功路径已在锁内清理；这里只处理早退分支，无锁 CAS
                    // 不抢 lifecycleLock，避免与持锁等待 onAppStatusChanged 的一方形成等待环。
                    // R152h（review 必修 1）：绑定任务在独立 bindingExecutor 上、registerApp 回调在
                    // executor 上，二者已分线程；锁外 CAS 不抢锁的理由仍然成立（不阻塞持锁等回调者）。
                    bindingGen.compareAndSet(gen, -1L)
                }
            }
            return buildJsonObject {
                put("status", "PENDING")
                put("action", "register")
                put("note", "蓝牙栈正在绑定 HID device 服务（Android 14+ 首次绑定可能需要 30-60 秒）。绑定完成后会自动完成注册——用 bt_hid_status 查询结果，status 返回 registered=true 即可用 bt_hid_send。保持 AndAgent 在前台可加速绑定。")
            }.toString()
        }
        // 本轮 proxy 全程由局部 holder 持有，绝不先写 BtHidRegistry。
        val hid = holder.proxy as? BluetoothHidDevice
        if (hid == null) {
            // 类型不符：显式用本轮局部 adapter close 后再返回（必修 4a，原实现直接 return 泄漏）。
            holder.proxy?.let { runCatching { adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) } }
            abandonRound()
            return "ERROR: 取得的 profile proxy 不是 BluetoothHidDevice"
        }

        val subclass = when (mode) {
            "keyboard" -> BluetoothHidDevice.SUBCLASS1_KEYBOARD
            "mouse" -> BluetoothHidDevice.SUBCLASS1_MOUSE
            else -> BluetoothHidDevice.SUBCLASS1_COMBO
        }
        val sdp = BluetoothHidDeviceAppSdpSettings(
            sdpName,
            "AndAgent Bluetooth HID ($mode)",
            "AndAgent",
            subclass,
            descriptor,
        )
        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 11250, BluetoothHidDeviceAppQosSettings.MAX,
        )

        val appLatch = CountDownLatch(1)
        val appRegistered = AtomicBoolean(false)
        val callback = object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                if (gen != BtHidRegistry.generation) return   // 迟到回调不改全局状态（必修 3）
                appRegistered.set(registered)
                BtHidRegistry.markRegistered(registered)
                appLatch.countDown()
            }

            override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                if (gen != BtHidRegistry.generation) return   // 迟到回调不混入新一轮连接表（必修 3）
                if (device == null) return
                if (state == BluetoothProfile.STATE_CONNECTED) BtHidRegistry.onConnected(device)
                else if (state == BluetoothProfile.STATE_DISCONNECTED) BtHidRegistry.onDisconnected(device)
            }

            override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
                if (gen != BtHidRegistry.generation) return   // 迟到回调不回复（必修 3）
                if (device == null) return
                val proxy = BtHidRegistry.proxy as? BluetoothHidDevice ?: return
                // 只对本机声明过的 INPUT 报告回复（键盘 8B / 鼠标 4B，按 Report ID 区分）。
                // 描述符还声明了 1B LED OUTPUT 报告——对 OUTPUT/FEATURE 的 GET_REPORT 本应用
                // 对应值回复，但本工具不维护 LED 状态镜像，按 Codex review 必修 3 显式
                // reportError(unsupported)，不给主机一个错误长度的伪答案。
                // R152d：分派规则与 PENDING 后台回调共用 BtHidCodec.getReportAction。
                runCatching {
                    when (BtHidCodec.getReportAction(BtHidRegistry.mode, type, id.toInt())) {
                        BtHidCodec.GetReportAction.REPLY_KEYBOARD ->
                            proxy.replyReport(device, type, id, BtHidCodec.keyboardReport())
                        BtHidCodec.GetReportAction.REPLY_MOUSE ->
                            proxy.replyReport(device, type, id, BtHidCodec.mouseReport())
                        BtHidCodec.GetReportAction.ERROR_UNSUPPORTED ->
                            proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                    }
                }
            }

            override fun onVirtualCableUnplug(device: BluetoothDevice?) {
                if (gen != BtHidRegistry.generation) return   // 迟到回调不改连接表（必修 3）
                device?.let { BtHidRegistry.onDisconnected(it) }
            }
        }
        callbackRef = callback

        val accepted = runCatching { hid.registerApp(sdp, null, qos, executor, callback) }.getOrDefault(false)
        if (!accepted) {
            // 必修 4b：显式用本轮局部 adapter close，绝不经过 BtHidRegistry.adapter
            // （失败路径 registry.adapter 仍是旧值/null，旧实现关不掉本次 proxy）。
            runCatching { adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
            abandonRound()
            return "ERROR: registerApp 被系统拒绝（蓝牙栈未就绪、权限不足或已有其他 App 占用 HID device 角色）"
        }
        // R135：registerApp 被接受 = proxy 可用 + 提交完成。onAppStatusChanged 的
        // registered=true 由回调异步置位（appRegistered），不再阻塞等待——5s 内未确认
        // 也返回 OK（附 pending 提示），send/status 会以真实 registry 状态为准。
        val confirmed = appLatch.await(5, TimeUnit.SECONDS)
        if (!confirmed || !appRegistered.get()) {
            runCatching { hid.getConnectedDevices().forEach { BtHidRegistry.onConnected(it) } }
            BtHidRegistry.bindProxy(hid)
            BtHidRegistry.adapter = adapter
            BtHidRegistry.mode = mode
            BtHidRegistry.sdpName = sdpName
            return buildJsonObject {
                put("status", "PENDING")
                put("action", "register")
                put("name", sdpName)
                put("mode", mode)
                put("registered", false)
                put("note", "registerApp 已提交，等待系统确认（onAppStatusChanged）。用 bt_hid_status 查询；若长时间 registered=false，重启蓝牙后重新 bt_hid_register。")
            }.toString()
        }

        // 确认成功：写入 registry（必修 4：本轮 adapter/proxy 进 registry）。
        runCatching { hid.getConnectedDevices().forEach { BtHidRegistry.onConnected(it) } }
        BtHidRegistry.bindProxy(hid)
        BtHidRegistry.adapter = adapter
        BtHidRegistry.mode = mode
        BtHidRegistry.sdpName = sdpName

        return buildJsonObject {
            put("status", "OK")
            put("action", "register")
            put("name", sdpName)
            put("mode", mode)
            put("descriptorBytes", descriptor.size)
            put("reportIdKeyboard", BtHidCodec.REPORT_ID_KEYBOARD)
            put("reportIdMouse", BtHidCodec.REPORT_ID_MOUSE)
            put("registered", BtHidRegistry.registered)
            put(
                "note",
                "SDP 服务已注册。目标设备必须已与本机配对，并在其系统蓝牙设置里主动连接本机的 HID 服务（Android 作为 HID device 通常由目标发起连接；部分目标连接后需在目标侧选「输入设备」用途）。连接建立前 bt_hid_send 会明确报错。",
            )
        }.toString()
    }

    /* ------------------------------ status ------------------------------ */

    /** R135：bt_hid_status——proxy/注册/连接全景，register PENDING 后的确认入口。 */
    private fun status(): String = buildJsonObject {
        // 允许在 lifecycleLock 内调用：ensureSubmitted 只做短等待（最长 8s 等 onAppStatusChanged），
        // 不会像旧 send 那样空等 20s proxy；status 需要它来推进 PENDING 惰性提交。
        ensureSubmitted()?.let { put("submitError", it) }
        val hid = BtHidRegistry.proxy as? BluetoothHidDevice
        put("proxyBound", hid != null)
        put("registered", BtHidRegistry.registered)
        put("mode", BtHidRegistry.mode ?: "")
        put("sdpName", BtHidRegistry.sdpName ?: "")
        val connected = if (hid != null) runCatching { hid.getConnectedDevices() }.getOrDefault(emptyList()) else emptyList()
        put("connectedHosts", connected.joinToString(", ") { it.address + "(" + (it.name ?: "?") + ")" })
        put("note", when {
            hid == null -> "未绑定：蓝牙栈 proxy 不可用（未注册或绑定失败）——bt_hid_register 重新发起"
            !BtHidRegistry.registered -> "proxy 已绑定但 SDP 注册未被系统确认（onAppStatusChanged 未到）；保持 AndAgent 在前台稍候，超过 1 分钟仍 false 则重启蓝牙重新 register"
            connected.isEmpty() -> "注册完成：请在目标设备的系统蓝牙里连接本机 HID 服务（Android 作为 HID device 通常由目标发起），连接后即可 bt_hid_send"
            else -> "就绪：可 bt_hid_send（target 填已连接的 host）"
        })
    }.toString()

    /* ------------------------------ unregister ---------------------------- */

    private fun unregister(): String {
        val hid = BtHidRegistry.proxy as? BluetoothHidDevice
        if (hid == null) {
            // R152f（review 必修 1）：proxy 尚未绑定但后台绑定任务仍在进行时，不能报「无需注销」，
            // 必须使该轮失效并唤醒等待者，返回 CANCELLED 语义。
            val binding = pendingSubmit != null || bindingGen.get() == BtHidRegistry.generation
            if (!binding) return "未注册：当前没有活动的蓝牙 HID 设备注册（无需注销）"
            bumpGeneration()
            resetState()
            return buildJsonObject {
                put("status", "CANCELLED")
                put("action", "unregister")
                put("unregisterAccepted", false)
                put("note", "已取消进行中的蓝牙 HID 注册（proxy 尚未绑定，未调用 unregisterApp）；需要时重新 bt_hid_register")
            }.toString()
        }
        bumpGeneration()   // 先自增，使本轮迟到回调立即失效（必修 3）
        val ok = runCatching { hid.unregisterApp() }.getOrDefault(false)
        releaseHidProxy()
        return buildJsonObject {
            put("status", if (ok) "OK" else "PARTIAL")
            put("action", "unregister")
            put("unregisterAccepted", ok)
            put("note", "已注销并恢复本机 HID host 角色；真实状态以 onAppStatusChanged 为准")
        }.toString()
    }

    /* -------------------------------- send -------------------------------- */

    private fun send(args: JsonObject): String {
        val type = (args.strArg("type") ?: "").lowercase()
        if (type !in setOf("key", "key_down", "key_up", "text", "mouse_move", "mouse_click")) {
            return "ERROR: type 仅支持 key|key_down|key_up|text|mouse_move|mouse_click"
        }
        val target = args.strArg("target") ?: return "ERROR: 缺少 target"
        // R152d：send 在 lifecycleLock 外执行（避免等待阻塞 status/unregister），因此并发
        // register/unregister 可能在发送期间把本轮注册作废（代际自增 + proxy 易主）。
        // 记录入口代际，发送前复核：变化即明确报错，绝不向已注销的 proxy 继续发报告。
        val genAtStart = BtHidRegistry.generation

        // R135/R152d：惰性提交放短临界区；proxy 等待在锁外（awaitProxy 用 wait/notify），
        // 否则 send 等待 20s 期间会阻塞 bt_hid_status / bt_hid_unregister。
        synchronized(lifecycleLock) { ensureSubmitted() }
            ?.let { return "ERROR: HID 注册未完成：$it（bt_hid_status 查询状态）" }
        var hid0 = BtHidRegistry.proxy as? BluetoothHidDevice
        if (hid0 == null && (pendingSubmit != null || bindingGen.get() == genAtStart)) {
            // R152f（review 必修 1）：传入口代际 token，unregister/register 自增代际后立即结束等待。
            BtHidRegistry.awaitProxy(20_000, genAtStart)
            // R152e（review 必修 3）：等待醒来后的惰性提交错误必须如实上报（不再丢弃）。
            synchronized(lifecycleLock) { ensureSubmitted() }
                ?.let { return "ERROR: HID 注册未完成：$it（bt_hid_status 查询状态）" }
            hid0 = BtHidRegistry.proxy as? BluetoothHidDevice
        }
        val hid = hid0 ?: return "ERROR: 尚未注册蓝牙 HID 设备：先 bt_hid_register(name, mode)；若刚执行过 register 且返回 PENDING，用 bt_hid_status 查询结果"
        if (!BtHidRegistry.registered) {
            return "ERROR: HID 应用未注册完成（onAppStatusChanged 未确认），请重新 bt_hid_register"
        }

        // R152e（review 必修 2）：send 只用局部连接快照解析目标，不回写全局 registry
        // （旧 send 在并发 unregister/register 之后回写会把旧连接重新塞进全局表）。
        val connected = runCatching { hid.getConnectedDevices() }.getOrDefault(emptyList())
        if (connected.isEmpty()) {
            return "ERROR: 目标设备未连接（需先在系统蓝牙配对并连接本机 HID 服务；Android 作为 HID device 通常由目标设备发起连接，部分目标连接后需要在目标侧选「输入设备」用途）"
        }
        val hostList = connected.joinToString { d -> d.address + "(" + (d.name ?: "?") + ")" }
        val device = BtHidRegistry.resolveIn(connected, target)
            ?: return "ERROR: 未找到目标设备：$target（当前已连接 HID host：$hostList）"
        if (runCatching { hid.getConnectionState(device) }.getOrDefault(-1) != BluetoothProfile.STATE_CONNECTED) {
            return "ERROR: 目标设备 ${device.address} 的 HID 连接状态不是 STATE_CONNECTED；请在对端重新连接本机 HID 服务"
        }

        val isMouseType = type in setOf("mouse_move", "mouse_click")
        val mode = BtHidRegistry.mode
        if (mode == "keyboard" && isMouseType) {
            return "ERROR: 当前注册为 keyboard 模式，无法发送鼠标报告；请 bt_hid_register(mode=combo|mouse) 重新注册"
        }
        if (mode == "mouse" && !isMouseType) {
            return "ERROR: 当前注册为 mouse 模式，无法发送键盘报告；请 bt_hid_register(mode=combo|keyboard) 重新注册"
        }

        val modifiers = BtHidCodec.parseModifiers(args.strArg("modifiers"))
            ?: return "ERROR: modifiers 含未知修饰键（支持 ctrl|shift|alt|gui|rctrl|rshift|ralt|rgui）"
        val reportId = if (isMouseType) BtHidCodec.REPORT_ID_MOUSE else BtHidCodec.REPORT_ID_KEYBOARD

        val reports = mutableListOf<ByteArray>()
        var sentChars = 0
        when (type) {
            "key", "key_down", "key_up" -> {
                if (type == "key_up") {
                    reports += BtHidCodec.keyboardReport(0, 0)   // 全零释放
                } else {
                    val keycode = args.intArg("keycode")
                        ?: return "ERROR: type=$type 需要 keycode"
                    if (!BtHidCodec.validKeycode(keycode)) {
                        return "ERROR: keycode 越界（0..255）：$keycode"
                    }
                    reports += BtHidCodec.keyboardReport(modifiers, keycode)
                    if (type == "key") reports += BtHidCodec.keyboardReport(0, 0)
                }
            }
            "text" -> {
                val text = args.strArg("text") ?: return "ERROR: type=text 需要 text"
                if (text.length > 200) return "ERROR: text 过长（上限 200 字符）"
                val usages = BtHidCodec.textToUsages(text)
                    ?: return "ERROR: text 含无法编码为 HID Usage 的字符（仅支持可打印 ASCII，中文/emoji 请用剪贴板或输入法）"
                for ((usage, shift) in usages) {
                    reports += BtHidCodec.keyboardReport(modifiers or shift, usage)
                    reports += BtHidCodec.keyboardReport(0, 0)
                }
                sentChars = text.length
            }
            "mouse_move" -> {
                reports += BtHidCodec.mouseReport(
                    dx = args.intArg("dx") ?: 0,
                    dy = args.intArg("dy") ?: 0,
                    wheel = args.intArg("wheel") ?: 0,
                )
            }
            "mouse_click" -> {
                val button = BtHidCodec.mouseButtonBit(args.strArg("button") ?: "left")
                    ?: return "ERROR: button 仅支持 left|right|middle"
                reports += BtHidCodec.mouseReport(buttons = button)
                reports += BtHidCodec.mouseReport(buttons = 0)
            }
        }

        var sent = 0
        var lastFailure = ""
        // R152d：text 模式逐条报告间留间隔（首条 0，其余 TEXT_REPORT_INTERVAL_MS），
        // 防 iOS/旧 Windows 轮询式 HID host 在轮询周期内丢键/粘键；非 text 全 0 不 sleep。
        val gaps = BtHidCodec.reportGapsMs(type, reports.size)
        synchronized(sendLock) {
            for ((index, report) in reports.withIndex()) {
                val gap = gaps.getOrElse(index) { 0L }
                // R152h（review 建议 3）：间隔 sleep 仍持 sendLock（保证多条报告连续发送），
                // 但不持 lifecycleLock，因此不阻塞 register/unregister/status。
                if (gap > 0) {
                    try {
                        Thread.sleep(gap)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                // R152e（review 必修 2）：代际/proxy 身份复核与实际 sendReport 放同一临界区——
                // register/unregister/status 都要拿 lifecycleLock，无法插在复核与发送之间。
                var stale = false
                val ok = synchronized(lifecycleLock) {
                    if (genAtStart != BtHidRegistry.generation || BtHidRegistry.proxy !== hid) {
                        stale = true
                        false
                    } else {
                        runCatching { hid.sendReport(device, reportId, report) }.getOrDefault(false)
                    }
                }
                if (stale) {
                    return "ERROR: HID 注册状态在发送期间已变更（并发 register/unregister），已停止发送（$sent/${reports.size} 条报告）"
                }
                if (!ok) {
                    lastFailure = "sendReport 被系统拒绝（连接可能已断开或 Report ID 与描述符不匹配）"
                    break
                }
                sent++
            }
        }
        if (lastFailure.isNotEmpty()) return "ERROR: $lastFailure（已成功发送 $sent/${reports.size} 条报告）"

        return buildJsonObject {
            put("status", "OK")
            put("action", "send")
            put("type", type)
            put("target", device.address)
            put("targetName", device.name ?: "")
            put("mode", mode)
            put("reportId", reportId)
            put("reportsSent", sent)
            if (sentChars > 0) put("charsTyped", sentChars)
            put("lastReportHex", BtHidCodec.hex(reports.last()))
            put("note", "key=按下+释放；key_down/key_up 分离；mouse_click=按下+释放两次 sendReport")
        }.toString()
    }
}
