package com.dc.andagent.glyphix

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * OPPO Watch S (Glyphix OS) 侧载通道 —— 对 OPPO Health 内置 Glyphix MAS 服务的 binder 客户端。
 *
 * 协议基于 com.glyphix.mas.* AIDL 的事务码与参数顺序整理：
 *  - bindService: action=com.xfaith.glyphix.WEAR_ENGINE_ACTION,
 *    component=com.heytap.health/com.glyphix.mas.service.WearEngineService,
 *    extras: packageName=本应用包名, appId="test", license="test"
 *  - onServiceConnected -> GlyphixWear.getMasVersion()（事务 14）
 *  - masVersion >= 2006003 -> getWearBinder(263)（事务 18）得 GlyphixWear263
 *  - registerHearBeatListener / registerRpcLogListener / subscribeAuthMessage
 *  - 认证回执 JSON 的 fingerprint 等于 license("test") 即通过，随后 sendMessage({event:1}) 通知表端
 *  - 安装走 installApp(appId, fd, "remote://mass/test<ts>.pkg", resolver)（事务 16）
 *  - 卸载/列表/启动走 execLpc(cmd, json, resolver)（事务 4）：app_uninstall_svc / app_list_svc / app_launch_svc
 */
class GlyphixMasClient private constructor(private val context: Context) {

    enum class State { IDLE, CONNECTING, READY, FAILED }

    data class ConnInfo(
        val state: State,
        val message: String,
        val masVersion: Int = 0,
        val deviceConnected: Boolean = false,
        val authenticated: Boolean = false,
    )

    private val appContext = context.applicationContext
    private val callerPackage: String = appContext.packageName
    private val mutex = Mutex()

    @Volatile private var state: State = State.IDLE
    @Volatile private var lastMessage: String = "尚未连接"
    @Volatile private var masVersion: Int = 0
    @Volatile private var authPassed = false
    @Volatile private var outer: IBinder? = null
    @Volatile private var wear: IBinder? = null

    private var connectLatch: CountDownLatch? = null
    @Volatile private var authLatch: CountDownLatch? = null
    private val rpcLogs = ArrayDeque<String>()
    @Volatile private var heartbeatEvents = 0

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            outer = service
            connectLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            outer = null
            wear = null
            state = State.FAILED
            lastMessage = "与 OPPO 健康 服务的连接已断开"
        }

        override fun onBindingDied(name: ComponentName?) {
            outer = null
            wear = null
            state = State.FAILED
            lastMessage = "Glyphix 服务绑定失效（onBindingDied）"
        }

        override fun onNullBinding(name: ComponentName?) {
            connectLatch?.countDown()
        }
    }

    fun info(): ConnInfo = ConnInfo(state, lastMessage, masVersion, deviceConnected(), authPassed)

    private fun deviceConnected(): Boolean {
        val w = wear ?: return false
        return runCatching { transactInt(w, TX26_HAS_DEVICE_CONNECT) { } != 0 }.getOrDefault(false)
    }

    /** 连接并就绪；失败返回带原因的 ConnInfo，不抛异常。 */
    suspend fun ensureConnected(timeoutMs: Long = 7000): ConnInfo = withContext(Dispatchers.IO) {
        mutex.withLock {
            // 注意：既有调试客户端的 connect 回调在 initConnection 之后立即算「连接成功」，并不等待认证回执；
            // 其 installApp / launchApp / getDeviceInfo / isWearAppInstalled 也不检查 authPass。
            // 只有 sendMessage 才校验 auth（认证回执是事件通道用的），因此这里不能拿认证当门槛。
            if (state == State.READY && wear != null) {
                return@withLock info()
            }
            if (!connectLocked(timeoutMs)) return@withLock info()
            info()
        }
    }

    private fun connectLocked(timeoutMs: Long): Boolean {
        if (state == State.READY && wear != null) return true
        state = State.CONNECTING
        authPassed = false
        val latch = CountDownLatch(1)
        connectLatch = latch
        val intent = Intent(ACTION_WEAR_ENGINE).apply {
            setComponent(ComponentName(HEALTH_PACKAGE, WEAR_ENGINE_SERVICE))
            putExtra("packageName", callerPackage)
            putExtra("appId", APP_ID)
            putExtra("license", LICENSE)
        }
        val bound = runCatching {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrElse { e ->
            state = State.FAILED
            lastMessage = "bindService 失败：${e.message ?: e.javaClass.simpleName}（手机上是否安装了 OPPO 健康？）"
            return false
        }
        if (!bound) {
            state = State.FAILED
            lastMessage = "bindService 返回 false（找不到 com.heytap.health 的 Glyphix 服务）"
            return false
        }
        val binder = outer ?: run {
            val connected = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (connected) outer else null
        }
        if (binder == null) {
            state = State.FAILED
            lastMessage = "等待 Glyphix 服务连接超时（${timeoutMs}ms）"
            return false
        }
        val version = runCatching {
            transactInt(binder, TX_WEAR_GET_MAS_VERSION, desc = DESC_WEAR) { }
        }.getOrElse { e ->
            state = State.FAILED
            lastMessage = "getMasVersion 失败：${e.message ?: e.javaClass.simpleName}"
            return false
        }
        masVersion = version
        if (version < MAS_VERSION_263) {
            state = State.FAILED
            lastMessage = "OPPO 健康的 Glyphix MAS 版本过旧（$version，需要 ≥$MAS_VERSION_263），请升级 OPPO 健康"
            return false
        }
        val wearBinder = runCatching { getWearBinder(binder, BINDER_VERSION_263) }.getOrElse { e ->
            state = State.FAILED
            lastMessage = "getWearBinder(263) 失败：${e.message ?: e.javaClass.simpleName}"
            return false
        }
        if (wearBinder == null) {
            state = State.FAILED
            lastMessage = "getWearBinder(263) 返回空 binder"
            return false
        }
        val desc = runCatching { wearBinder.interfaceDescriptor }.getOrNull()
        if (desc == DESC_WEAR) {
            state = State.FAILED
            lastMessage = "getWearBinder(263) 返回了外层 GlyphixWear binder（descriptor=$desc）——此 OPPO 健康版本不支持 263 子接口"
            return false
        }
        wear = wearBinder
        val warnings = mutableListOf<String>()
        var authOk = false
        val stepHeartbeat: () -> Unit = {
            transactVoid(wearBinder, TX26_REGISTER_HEARTBEAT) {
                it.writeString(callerPackage); it.writeString(APP_ID); it.writeStrongBinder(heartbeatStub)
            }
        }
        val stepRpcLog: () -> Unit = {
            transactVoid(wearBinder, TX26_REGISTER_RPC_LOG) { it.writeStrongBinder(rpcLogStub) }
        }
        val stepAuth: () -> Unit = { authOk = subscribeAuth(wearBinder) }
        for ((name, block) in listOf("heartbeat" to stepHeartbeat, "rpcLog" to stepRpcLog, "subscribeAuth" to stepAuth)) {
            try {
                block()
            } catch (e: Throwable) {
                warnings += "$name: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (!authOk) {
            state = State.FAILED
            lastMessage = "初始化失败（binder=${desc ?: "?"}）：${warnings.joinToString("; ").ifEmpty { "subscribeAuth 未完成" }}"
            return false
        }
        state = State.READY
        lastMessage = if (warnings.isEmpty()) "已连接 Glyphix MAS（v$version）"
        else "已连接 Glyphix MAS（v$version，警告：${warnings.joinToString("; ")}）"
        return true
    }

    private fun subscribeAuth(w: IBinder): Boolean {
        authLatch = CountDownLatch(1)
        transactVoid(w, TX26_SUBSCRIBE_AUTH) {
            it.writeString(callerPackage); it.writeString("wear-engine-auth-$callerPackage")
            it.writeStrongBinder(authStub)
        }
        return true
    }

    private fun waitAuthLocked(timeoutMs: Long) {
        var ok = awaitAuth(timeoutMs)
        if (!ok && !deviceConnected()) {
            authPassed = false
            lastMessage = "已连接服务但手表未连接 OPPO 健康（手表可能深睡/蓝牙断开）：唤醒手表并确认 OPPO 健康 已连接后重试"
            return
        }
        if (!ok) {
            // 手表在线却未回认证：重新订阅一次再等 5s（部分版本订阅后需要重新触发）
            runCatching { subscribeAuth(wear!!) }
            ok = awaitAuth(5000)
        }
        authPassed = ok
        lastMessage = if (ok) "已认证，通道就绪"
        else "手表已连接但未回认证（请确认表屏已亮且 OPPO 健康 在后台；重试 glyphix_status 可重建订阅）"
    }

    /** 仅用于诊断展示：短等一次认证回执，不影响连接状态判定。 */
    fun awaitAuthBrief(timeoutMs: Long = 800): Boolean {
        if (authPassed) return true
        return awaitAuth(timeoutMs)
    }

    private fun awaitAuth(timeoutMs: Long): Boolean {
        val latch = authLatch ?: return false
        return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false) && authPassed
    }

    /** 认证通过后回发 OnOpen 事件（按既有协议行为）。 */
    private fun sendOpenEvent() {
        val w = wear ?: return
        runCatching {
            val json = JSONObject().put("event", 1).put("data", JSONObject()).toString()
            transactVoid(w, TX26_SEND_MESSAGE) {
                it.writeString(callerPackage); it.writeString(APP_ID); it.writeString(json)
                it.writeStrongBinder(noopResolver)
            }
        }
    }

    /* ------------------------------ LPC / 安装 / 启动 ------------------------------ */

    suspend fun execLpc(cmd: String, argsJson: String = "{}", timeoutMs: Long = 8000): String =
        withContext(Dispatchers.IO) {
            val w = wear ?: return@withContext "ERROR: 尚未连接 Glyphix 服务（先调用 glyphix_status）"
            val d = CompletableDeferred<Pair<Boolean, String?>>()
            val resolver = progressResolver(d)
            runCatching {
                transactVoid(w, TX26_EXEC_LPC) {
                    it.writeString(cmd); it.writeString(argsJson); it.writeStrongBinder(resolver)
                }
            }.onFailure { return@withContext "ERROR: execLpc($cmd) 发送失败：${it.message ?: it.javaClass.simpleName}" }
            val res = withTimeoutOrNull(timeoutMs) { d.await() }
            when {
                res == null -> "ERROR: execLpc($cmd) 超时 ${timeoutMs}ms 无回执"
                res.first -> "OK: ${res.second ?: ""}"
                else -> "ERROR: ${res.second ?: "表端返回失败"}"
            }
        }

    suspend fun listApps(timeoutMs: Long = 8000): String =
        execLpc("app_list_svc", resolverArgs(JSONObject()), timeoutMs)

    suspend fun uninstall(packageName: String, timeoutMs: Long = 10000): String {
        val args = resolverArgs(JSONObject().put("name", packageName))
        return execLpc("app_uninstall_svc", args, timeoutMs)
    }

    suspend fun launch(packageName: String, timeoutMs: Long = 8000): String =
        execLpc("app_launch_svc", resolverArgs(JSONObject().put("name", packageName)), timeoutMs)

    suspend fun install(pkgFile: File, timeoutMs: Long = 60000): String = withContext(Dispatchers.IO) {
        if (!pkgFile.isFile) return@withContext "ERROR: 文件不存在：${pkgFile.absolutePath}"
        val w = wear ?: return@withContext "ERROR: 尚未连接 Glyphix 服务（先调用 glyphix_status）"
        val d = CompletableDeferred<Pair<Boolean, String?>>()
        val resolver = progressResolver(d)
        val pfd = runCatching { ParcelFileDescriptor.open(pkgFile, ParcelFileDescriptor.MODE_READ_ONLY) }
            .getOrElse { return@withContext "ERROR: 打开包文件失败：${it.message}" }
        try {
            transactVoid(w, TX26_INSTALL_APP) {
                it.writeString(APP_ID)
                it.writeInt(1)
                pfd.writeToParcel(it, 0)
                it.writeString("remote://mass/test${System.currentTimeMillis()}.pkg")
                it.writeStrongBinder(resolver)
            }
            val res = withTimeoutOrNull(timeoutMs) { d.await() }
            when {
                res == null -> "ERROR: 安装超时 ${timeoutMs}ms 无回执（可用 glyphix_log 看表端日志）"
                res.first -> "OK: ${res.second ?: "安装成功"}"
                else -> "ERROR: ${res.second ?: "表端拒绝安装"}"
            }
        } catch (e: Exception) {
            "ERROR: 安装异常：${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { pfd.close() }
        }
    }

    suspend fun deviceInfo(timeoutMs: Long = 6000): String = withContext(Dispatchers.IO) {
        val w = wear ?: return@withContext "ERROR: 尚未连接 Glyphix 服务"
        val d = CompletableDeferred<Pair<Boolean, String?>>()
        val resolver = progressResolver(d)
        runCatching {
            transactVoid(w, TX26_GET_DEVICE_INFO) {
                it.writeString(callerPackage); it.writeStrongBinder(resolver)
            }
        }.onFailure { return@withContext "ERROR: getDeviceInfo 发送失败：${it.message}" }
        val res = withTimeoutOrNull(timeoutMs) { d.await() }
        when {
            res == null -> "ERROR: getDeviceInfo 超时"
            res.first -> res.second ?: ""
            else -> "ERROR: ${res.second ?: "getDeviceInfo 失败"}"
        }
    }

    suspend fun setRpcLog(on: Boolean, timeoutMs: Long = 6000): String = withContext(Dispatchers.IO) {
        val w = wear ?: return@withContext "ERROR: 尚未连接 Glyphix 服务"
        val d = CompletableDeferred<Pair<Boolean, String?>>()
        val resolver = progressResolver(d)
        runCatching {
            transactVoid(w, TX26_EXEC_LPC) {
                it.writeString("toggle_rpc_log_feature")
                it.writeString(JSONObject().put("status", if (on) 1 else 0).toString())
                it.writeStrongBinder(resolver)
            }
        }.onFailure { return@withContext "ERROR: toggle_rpc_log_feature 发送失败：${it.message}" }
        val res = withTimeoutOrNull(timeoutMs) { d.await() }
        when {
            res == null -> "ERROR: toggle_rpc_log_feature 超时"
            res.first -> "OK: ${res.second ?: "已切换"}"
            else -> "ERROR: ${res.second ?: "切换失败"}"
        }
    }

    fun rpcLogs(): List<String> = synchronized(rpcLogs) { rpcLogs.toList() }

    fun clearRpcLogs() = synchronized(rpcLogs) { rpcLogs.clear() }

    fun heartbeatCount(): Int = heartbeatEvents

    private fun resolverArgs(body: JSONObject): String {
        val out = JSONObject(body.toString())
        out.put("gx_mas_resolver_id", "andagent_${System.currentTimeMillis()}")
        out.put("gx_mas_rpc_timeout", 8000)
        out.put("gx_mas_rpc_retry", 0)
        return out.toString()
    }

    /* ------------------------------ binder 回调桩 ------------------------------ */

    private fun progressResolver(d: CompletableDeferred<Pair<Boolean, String?>>) = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                1 -> {
                    data.enforceInterface(DESC_PROGRESS)
                    val s = data.readString()
                    if (!d.isCompleted) d.complete(true to s)
                    reply?.let { it.writeNoException() }
                    return true
                }
                2 -> {
                    data.enforceInterface(DESC_PROGRESS)
                    val s = data.readString()
                    if (!d.isCompleted) d.complete(false to s)
                    reply?.let { it.writeNoException() }
                    return true
                }
                3 -> {
                    data.enforceInterface(DESC_PROGRESS)
                    data.readString()
                    reply?.let { it.writeNoException() }
                    return true
                }
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(DESC_PROGRESS)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val noopResolver: Binder by lazy { progressResolver(CompletableDeferred()) }

    private val heartbeatStub = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                1 -> {
                    data.enforceInterface(DESC_HEARTBEAT)
                    heartbeatEvents++
                    reply?.let { it.writeNoException() }
                    return true
                }
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(DESC_HEARTBEAT)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val authStub = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                1 -> {
                    data.enforceInterface(DESC_MESSAGE)
                    val s = data.readString()
                    val ok = runCatching {
                        JSONObject(s ?: "").optString("fingerprint") == LICENSE
                    }.getOrDefault(false)
                    if (ok && !authPassed) {
                        authPassed = true
                        sendOpenEvent()
                    }
                    authLatch?.countDown()
                    reply?.let { it.writeNoException() }
                    return true
                }
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(DESC_MESSAGE)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val rpcLogStub = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                1 -> {
                    data.enforceInterface(DESC_MESSAGE)
                    val s = data.readString()
                    if (s != null) {
                        synchronized(rpcLogs) {
                            rpcLogs.addLast(s)
                            while (rpcLogs.size > MAX_RPC_LOGS) rpcLogs.removeFirst()
                        }
                    }
                    reply?.let { it.writeNoException() }
                    return true
                }
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(DESC_MESSAGE)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    /* ------------------------------ parcel 原语 ------------------------------ */

    private fun transactInt(binder: IBinder, code: Int, desc: String = DESC_WEAR263, write: (Parcel) -> Unit): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(desc)
            write(data)
            if (!binder.transact(code, data, reply, 0)) throw IllegalStateException("binder 拒绝了事务 $code")
            reply.readException()
            return reply.readInt()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun getWearBinder(outerBinder: IBinder, version: Int): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESC_WEAR)
            data.writeInt(version)
            if (!outerBinder.transact(TX_WEAR_GET_WEAR_BINDER, data, reply, 0)) {
                throw IllegalStateException("binder 拒绝了事务 $TX_WEAR_GET_WEAR_BINDER")
            }
            reply.readException()
            return reply.readStrongBinder()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactVoid(binder: IBinder, code: Int, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESC_WEAR263)
            write(data)
            if (!binder.transact(code, data, reply, 0)) {
                throw IllegalStateException("binder 拒绝了事务 $code")
            }
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        const val HEALTH_PACKAGE = "com.heytap.health"
        const val WEAR_ENGINE_SERVICE = "com.glyphix.mas.service.WearEngineService"
        const val ACTION_WEAR_ENGINE = "com.xfaith.glyphix.WEAR_ENGINE_ACTION"
        const val APP_ID = "test"
        const val LICENSE = "test"
        const val MAS_VERSION_263 = 2006003
        /** getWearBinder(int) 的参数是 binder 接口版本号（263），不是 MAS 版本号阈值。 */
        const val BINDER_VERSION_263 = 263
        const val MAX_RPC_LOGS = 200

        const val DESC_WEAR = "com.glyphix.mas.GlyphixWear"
        const val DESC_WEAR263 = "com.glyphix.mas.GlyphixWear263"
        const val DESC_PROGRESS = "com.glyphix.mas.WearEngineProgressResolver"
        const val DESC_MESSAGE = "com.glyphix.mas.WearEngineMessageResolver"
        const val DESC_HEARTBEAT = "com.glyphix.mas.WearEngineHearBeatResolver"

        // GlyphixWear (外门面)
        const val TX_WEAR_GET_MAS_VERSION = 14
        const val TX_WEAR_GET_WEAR_BINDER = 18

        // GlyphixWear263（事务码来自反编译 Proxy 逐一核对）
        const val TX26_HAS_DEVICE_CONNECT = 1
        const val TX26_REGISTER_RPC_LOG = 3
        const val TX26_EXEC_LPC = 4
        const val TX26_GET_DEVICE_INFO = 7
        const val TX26_IS_APP_INSTALLED = 8
        const val TX26_LAUNCH_APP = 9
        const val TX26_SEND_MESSAGE = 10
        const val TX26_REGISTER_HEARTBEAT = 11
        const val TX26_INSTALL_APP = 16
        const val TX26_SUBSCRIBE_AUTH = 17

        @Volatile private var instance: GlyphixMasClient? = null

        fun get(context: Context): GlyphixMasClient =
            instance ?: synchronized(this) {
                instance ?: GlyphixMasClient(context).also { instance = it }
            }
    }
}
