package com.dc.andagent.watchface

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import android.provider.Settings
import dalvik.system.DexClassLoader
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.ArrayList
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pushes an enginewf watch-face .bin to an OPPO Watch S over the phone <-> watch Bluetooth
 * channel by driving ColorOS' Accessory Framework (com.heytap.accessory) and the watch-face
 * file-transfer agent that lives in OPPO Health (com.heytap.health / LauncherFtAgent).
 *
 * Call [push] on a background thread.
 */
class WatchFacePusher(private val context: Context) {

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val trace: List<String>,
        val authState: String,
    )

    companion object {
        private const val ACCESSORY_PKG = "com.heytap.accessory"
        private const val HEALTH_PKG = "com.heytap.health"
        private const val FILE_SERVICE_CLS = "com.oplus.pantaconnect.datatrans.platform.services.FileService"
        private const val FW_SERVICE_CLS = "com.oplus.pantaconnect.datatrans.platform.services.FrameworkService"
        private const val I_FILE_MANAGER = "com.heytap.accessory.core.IFileManager"
        private const val I_FRAMEWORK_MANAGER = "com.heytap.accessory.api.IFrameworkManager"
        private const val LAUNCHER_FT_AGENT = "com.heytap.health.watch.oaf.LauncherFtAgent"
        private const val MY_FT_AGENT = "com.dc.andagent.watchface.FtAgent"
        private const val MY_SVC_AGENT = "com.dc.andagent.watchface.SvcAgent"
        private const val HEADER_LEN = 32
        private const val FOOTER_LEN = 32
        private const val FLAG_GRANT_READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
        @Volatile private var sharedLoader: ClassLoader? = null
        private val pushGate = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val traceLines = ArrayList<String>()
    private val traceLock = Any()

    private var cl: DexClassLoader? = null
    private var ifl: Any? = null
    private var ifm: Any? = null
    private var clientId = -1L
    private var myFtAgentId = -1
    private var mySvcAgentId = -1
    private var healthFtAgent = -1
    @Volatile private var liveAccId = -1L
    @Volatile private var ftPeerId = -1
    @Volatile private var svcPeerId = -1
    @Volatile private var ftPeer: Any? = null
    @Volatile private var svcPeer: Any? = null
    @Volatile private var ftConnId: String? = null
    @Volatile private var svcConnId: String? = null
    private var wireFileName = "com.heytap.wearable.enginewf.CUSTOM01.bin"
    private var uniqueId = ""
    private var wfLen = 0L
    private val connections = ArrayList<ServiceConnection>()

    private fun record(s: String) {
        synchronized(traceLock) {
            if (traceLines.size > 300) traceLines.removeAt(0)
            traceLines.add(s)
        }
        try {
            android.util.Log.i("AndAgentWF", s)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ reflection glue

    private fun asInterface(stubName: String, binder: IBinder?): Any? {
        return try {
            val loader = cl ?: return null
            val stub = Class.forName(stubName, false, loader)
            val m = stub.getDeclaredMethod("asInterface", IBinder::class.java)
            m.isAccessible = true
            m.invoke(null, binder)
        } catch (t: Throwable) {
            record("asInterface($stubName) 失败: ${t.message}")
            null
        }
    }

    private fun call(target: Any?, name: String, sig: Array<Class<*>>, vararg args: Any?): Any? {
        if (target == null) return null
        return try {
            val m = target.javaClass.getMethod(name, *sig)
            m.invoke(target, *args)
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            record("$name 调用异常: ${cause.javaClass.simpleName} ${cause.message ?: ""}")
            null
        }
    }

    private fun parseInt(o: Any?): Int = try {
        Integer.parseInt(o.toString())
    } catch (t: Throwable) {
        -1
    }

    private fun proxy(iface: Class<*>, binder: IBinder): Any {
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), object : InvocationHandler {
            override fun invoke(p: Any?, m: Method, a: Array<out Any?>?): Any? {
                if ("asBinder" == m.name) return binder
                return when (m.returnType) {
                    Boolean::class.javaPrimitiveType -> true
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        })
    }

    private inner class CbBinder(
        private val desc: String,
        private val c1: ((Bundle?) -> Unit)?,
        private val c2: ((Bundle?) -> Unit)?,
    ) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code in 1..0xFFFFFF) data.enforceInterface(desc)
            if (code == 1598968902) {
                reply?.writeString(desc)
                return true
            }
            if (code == 1 || code == 2) {
                try {
                    val b: Bundle? = if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data) else null
                    if (b != null) sharedLoader?.let { b.classLoader = it }
                    if (code == 1) c1?.invoke(b) else c2?.invoke(b)
                } catch (_: Throwable) {
                }
                reply?.writeNoException()
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private inner class DeathBinder(private val appName: String) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val d = "com.heytap.accessory.api.IDeathCallback"
            if (code in 1..0xFFFFFF) data.enforceInterface(d)
            if (code == 1598968902) {
                reply?.writeString(d)
                return true
            }
            if (code == 1) {
                reply?.writeNoException()
                reply?.writeString(appName)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    // ------------------------------------------------------------ binding

    private fun bindServiceBlocking(action: String, serviceCls: String, ifaceName: String, timeoutSec: Long = 10): Any? {
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<Any>(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                holder[0] = asInterface("$ifaceName\$Stub", binder)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        return try {
            val it = Intent(action).setComponent(ComponentName(ACCESSORY_PKG, serviceCls))
            val bound = context.bindService(it, conn, Context.BIND_AUTO_CREATE)
            connections.add(conn)
            if (bound) latch.await(timeoutSec, TimeUnit.SECONDS)
            if (latch.count > 0) {
                record("绑定 $serviceCls 超时")
                null
            } else {
                holder[0]
            }
        } catch (t: Throwable) {
            record("绑定 $serviceCls 异常: ${t.message}")
            null
        }
    }

    private fun unbindAll() {
        for (c in connections) {
            try {
                context.unbindService(c)
            } catch (_: Throwable) {
            }
        }
        connections.clear()
    }

    // ------------------------------------------------------------ protocol pieces

    private fun varint(v: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var x = v
        while ((x and -128) != 0) {
            out.write((x and 127) or 128)
            x = x ushr 7
        }
        out.write(x and 127)
        return out.toByteArray()
    }

    private fun buildAskStatusProto(uid: String, totalSize: Int): ByteArray {
        val nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toByteArray(Charsets.UTF_8)
        val uidBytes = uid.toByteArray(Charsets.UTF_8)

        val a = java.io.ByteArrayOutputStream()
        a.write(10); a.write(varint(nonce.size)); a.write(nonce)
        a.write(16); a.write(varint(15))
        a.write(32); a.write(varint(1))
        val aBytes = a.toByteArray()

        val b = java.io.ByteArrayOutputStream()
        b.write(8); b.write(varint(totalSize))
        b.write(26); b.write(varint(uidBytes.size)); b.write(uidBytes)
        val bBytes = b.toByteArray()

        val c = java.io.ByteArrayOutputStream()
        c.write(58); c.write(varint(bBytes.size)); c.write(bBytes)
        val cBytes = c.toByteArray()

        val out = java.io.ByteArrayOutputStream()
        out.write(10); out.write(varint(aBytes.size)); out.write(aBytes)
        out.write(26); out.write(varint(cBytes.size)); out.write(cBytes)
        return out.toByteArray()
    }

    private fun extractPeer(obj: Any?, isFt: Boolean) {
        if (obj == null) return
        var id = -1
        for (mname in listOf("getAgentId", "getId")) {
            if (id > 0) break
            try {
                val m = obj.javaClass.getMethod(mname)
                id = parseInt(m.invoke(obj))
                record("  peer.$mname()=$id")
            } catch (t: Throwable) {
                record("  peer.$mname 不可用: ${t.javaClass.simpleName}")
            }
        }
        for (fname in listOf("mAgentId", "agentId", "id", "mId")) {
            if (id > 0) break
            try {
                val f: Field = obj.javaClass.getDeclaredField(fname)
                f.isAccessible = true
                id = parseInt(f.get(obj))
            } catch (_: Throwable) {
            }
        }
        if (id <= 0) id = if (isFt) 28 else 26
        var accId = -1L
        try {
            val acc = obj.javaClass.getMethod("getAccessory").invoke(obj)
            if (acc != null) {
                val f = acc.javaClass.getDeclaredField("mId")
                f.isAccessible = true
                val v = f.get(acc)
                accId = when (v) {
                    is Long -> v
                    is Int -> v.toLong()
                    else -> -1L
                }
            }
        } catch (_: Throwable) {
        }
        if (accId > 0) liveAccId = accId
        if (isFt) {
            ftPeer = obj
            ftPeerId = id
        } else {
            svcPeer = obj
            svcPeerId = id
        }
        record("发现${if (isFt) "文件" else "服务"}通道 peer: id=$id accessory=$accId")
    }

    private fun findPeer(agentId: Int, isFt: Boolean, peerCallbackClass: Class<*>): Boolean {
        if (agentId <= 0) return false
        val latch = CountDownLatch(1)
        val cbBinder = CbBinder(
            "com.heytap.accessory.api.IPeerAgentCallback",
            { bundle ->
                if (bundle != null) {
                    record("findPeerAgents($agentId) 回调 keys=${bundle.keySet()}")
                    for (k in bundle.keySet()) {
                        val v = bundle.get(k)
                        if (v is ArrayList<*>) {
                            record("  列表 $k size=${v.size} first=${v.firstOrNull()?.javaClass?.name}")
                            if (v.isNotEmpty()) {
                                extractPeer(v[0], isFt)
                                latch.countDown()
                            }
                        }
                    }
                }
            },
            null,
        )
        val ret = call(
            ifm, "findPeerAgents",
            arrayOf(Long::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!, String::class.java, peerCallbackClass),
            clientId, -1L, agentId.toString(), proxy(peerCallbackClass, cbBinder),
        )
        record("findPeerAgents($agentId) 返回=$ret")
        val ok = latch.await(8, TimeUnit.SECONDS)
        if (!ok) record("findPeerAgents($agentId) 8s 内无回调")
        return ok
    }

    private fun connectPeer(agentId: Int, peer: Any?, tag: String, connCbClass: Class<*>, chanCbClass: Class<*>, waitSec: Long = 12): Boolean {
        if (agentId <= 0 || peer == null) return false
        val latch = CountDownLatch(1)
        val connBinder = CbBinder(
            "com.heytap.accessory.api.IServiceConnectionCallback",
            { bundle ->
                if (bundle != null) {
                    record("$tag 连接回调 keys=${bundle.keySet()}")
                    val cid = bundle.get("connectionId")
                    if (cid != null) {
                        record("$tag connectionId=$cid")
                        if (tag == "SVC") svcConnId = cid.toString() else ftConnId = cid.toString()
                    } else {
                        record("$tag 连接回调里没有 connectionId")
                    }
                } else {
                    record("$tag 连接回调 bundle=null")
                }
                latch.countDown()
            },
            null,
        )
        val chanBinder = CbBinder(
            "com.heytap.accessory.api.IServiceChannelCallback",
            { bundle ->
                if (bundle != null) {
                    val bytes = bundle.get("com.heytap.accessory.adapter.extra.READ_BYTES")
                    if (bytes is ByteArray) record("$tag 收到回包 len=${bytes.size}")
                }
            },
            null,
        )
        val ret = call(
            ifm, "requestServiceConnection",
            arrayOf(Long::class.javaPrimitiveType!!, String::class.java, peer.javaClass, connCbClass, chanCbClass),
            clientId, agentId.toString(), peer, proxy(connCbClass, connBinder), proxy(chanCbClass, chanBinder),
        )
        record("requestServiceConnection($tag agent=$agentId) 返回=$ret")
        val ok = latch.await(waitSec, TimeUnit.SECONDS)
        if (!ok) record("$tag 通道 ${waitSec}s 内无连接回调（返回码=$ret）")
        return ok
    }

    private fun buildPushCommand(containerId: String, uri: String, fileSize: Long): String {
        val o = JSONObject()
        o.put("OpCode", 4)
        val p = JSONObject()
        p.put("SourcePath", uri)
        p.put("DestinationPath", "")
        p.put("PeerId", ftPeerId.toString())
        p.put("ContainerId", containerId)
        p.put("AccessoryId", liveAccId)
        p.put("FileSize", fileSize)
        p.put("FileName", wireFileName)
        p.put("FileURI", uri)
        p.put("PackageName", context.packageName)
        p.put("AgentClassName", LAUNCHER_FT_AGENT)
        p.put("FileInfo", "WF://wf/add")
        o.put("Parameters", p)
        return o.toString()
    }

    private fun pushBin(uri: String): Boolean {
        val candidates = LinkedHashSet<String>()
        for (id in listOf(myFtAgentId, healthFtAgent)) {
            if (id > 0) candidates.add(id.toString())
        }
        for (containerId in candidates) {
            val res = call(ifl, "sendCommand", arrayOf(String::class.java), buildPushCommand(containerId, uri, wfLen))
            if (res is Bundle) record("sendCommand 回调 keys=${res.keySet()} => $res")
            val txId = ((res as? Bundle)?.get("ID") as? Int) ?: -1
            if (txId <= 0) {
                record("sendCommand(container=$containerId) 未返回有效事务 ID（$txId）")
                continue
            }
            record("已下发传输命令 txId=$txId container=$containerId")
            val done = CountDownLatch(1)
            val okFlag = booleanArrayOf(false)
            var lastLoggedPct = -100
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    if (resultCode == 100) {
                        val raw = resultData?.getString("CallBackJson") ?: ""
                        val pct = Regex("\"progress\"\\s*:\\s*(\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                        if (pct < 0 || pct - lastLoggedPct >= 10 || pct == 100) {
                            lastLoggedPct = pct
                            record("传输中… progress=$pct%（${raw.take(120)}）")
                        }
                    } else if (resultCode == 101) {
                        okFlag[0] = true
                        done.countDown()
                    } else if (resultCode == 102) {
                        record("表端返回传输失败(102)")
                        done.countDown()
                    } else {
                        record("传输回调码 $resultCode")
                    }
                }
            }
            call(ifl, "registerCallbackFacilitator", arrayOf(Int::class.javaPrimitiveType!!, ResultReceiver::class.java), txId, receiver)
            val finished = done.await(180, TimeUnit.SECONDS)
            if (!finished) {
                record("传输超时(180s)")
                return false
            }
            if (okFlag[0]) return true
        }
        return false
    }

    // ------------------------------------------------------------ entry point

    fun push(binFile: File, wireNameHint: String? = null): Outcome {
        if (!pushGate.compareAndSet(false, true)) {
            return Outcome(false, "已有表盘推送任务正在进行，请稍候再试", emptyList(), "未修改")
        }
        traceLines.clear()
        var authStateAction = "未修改"
        var prevAuth: String? = null
        var wroteAuth = false
        var originalMissing = false
        var result = Outcome(false, "推送未开始", emptyList(), authStateAction)
        val cr = context.contentResolver
        try {
            prevAuth = try {
                Settings.Secure.getString(cr, "authentication_state")
            } catch (t: Throwable) {
                authStateAction = "无法读取 secure setting（${t.javaClass.simpleName}）"
                ""
            }
            val trimmed = prevAuth?.trim()
            if (trimmed == "1") {
                // Already opened from outside (e.g. adb): use it as-is, do not touch or restore it.
                authStateAction = "当前值=1（外部已开启），本次不修改也不恢复"
            } else if (trimmed != null && trimmed.isNotEmpty() && trimmed != "0" && trimmed != "null") {
                result = Outcome(
                    false,
                    "authentication_state 当前为 $trimmed（仅支持 0 或不存在）：请先执行 adb shell settings put secure authentication_state 0 后重试",
                    emptyList(), authStateAction,
                )
                return result.copy(trace = snapshot(), authState = authStateAction)
            } else {
                originalMissing = trimmed == null || trimmed.isEmpty() || trimmed == "null"
                try {
                    val ok = Settings.Secure.putString(cr, "authentication_state", "1")
                    if (ok) {
                        wroteAuth = true
                        authStateAction = "已临时置 1（将恢复为 ${if (originalMissing) "删除" else "0"}）"
                    } else {
                        authStateAction = "写入 secure setting 返回 false（继续尝试）"
                    }
                } catch (t: Throwable) {
                    authStateAction = "无法修改 secure setting（${t.javaClass.simpleName}）：可执行 adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS 后重试"
                }
            }
            result = try {
                pushInternal(binFile, authStateAction, wireNameHint)
            } catch (t: Throwable) {
                record("异常: ${t.javaClass.simpleName}: ${t.message}")
                Outcome(false, "推送失败：${t.message ?: t.javaClass.simpleName}", emptyList(), authStateAction)
            }
        } finally {
            releaseOaf()
            unbindAll()
            try {
                WatchFaceProvider.targetFile(context).delete()
            } catch (_: Throwable) {
            }
            try {
                context.revokeUriPermission(WatchFaceProvider.uri(), FLAG_GRANT_READ)
            } catch (_: Throwable) {
            }
            if (wroteAuth) {
                try {
                    if (originalMissing) {
                        cr.delete(Settings.Secure.getUriFor("authentication_state"), null, null)
                    } else {
                        Settings.Secure.putString(cr, "authentication_state", "0")
                    }
                    val back = try {
                        Settings.Secure.getString(cr, "authentication_state")
                    } catch (_: Throwable) {
                        null
                    }
                    val expected = if (originalMissing) null else "0"
                    if (back == expected) {
                        record("已恢复 authentication_state（${if (originalMissing) "已删除（原为缺失）" else "=0"}）")
                    } else {
                        record("⚠ 恢复 authentication_state 结果异常：当前=$back，期望=${expected ?: "已删除"}")
                    }
                } catch (t: Throwable) {
                    record("⚠ 恢复 authentication_state 失败：${t.message}")
                }
            }
            pushGate.set(false)
        }
        // snapshot after cleanup so restore warnings are visible
        return result.copy(trace = snapshot(), authState = authStateAction)
    }

    private fun snapshot(): List<String> = synchronized(traceLock) { traceLines.toList() }

    private fun pushInternal(binFile: File, authStateAction: String, wireNameHint: String? = null): Outcome {
        if (!binFile.isFile || binFile.length() < 64) {
            return Outcome(false, "表盘文件不存在或过小：${binFile.absolutePath}", snapshot(), authStateAction)
        }
        val raw = binFile.readBytes()
        val info = EngineWf.validate(raw, wireNameHint)
        if (!info.ok) {
            return Outcome(false, "表盘校验未通过：${info.issues.joinToString("; ").ifEmpty { "结构不符" }}", snapshot(), authStateAction)
        }
        wireFileName = info.wireFileName
        uniqueId = info.uniqueId
        wfLen = raw.size.toLong()

        // serve the package through our ContentProvider
        val target = WatchFaceProvider.targetFile(context)
        target.parentFile?.mkdirs()
        target.writeBytes(raw)
        val uri = WatchFaceProvider.uri().toString()
        try {
            context.grantUriPermission(ACCESSORY_PKG, WatchFaceProvider.uri(), FLAG_GRANT_READ)
            record("已授权 $ACCESSORY_PKG 读取 $uri")
        } catch (t: Throwable) {
            record("grantUriPermission 失败：${t.message}")
        }

        record("加载 Accessory Framework")
        cl = try {
            val src = context.packageManager.getPackageInfo(ACCESSORY_PKG, 0).applicationInfo.sourceDir
            DexClassLoader(src, File(context.cacheDir, "wf_af").absolutePath, null, context.classLoader)
        } catch (t: Throwable) {
            return Outcome(
                false,
                "未找到 com.heytap.accessory（${t.message ?: "NameNotFound"}）：此功能仅支持 OPPO/一加/真我手机",
                snapshot(), authStateAction,
            )
        }
        sharedLoader = cl

        ifl = bindServiceBlocking("com.heytap.accessory.IAfFtManager", FILE_SERVICE_CLS, I_FILE_MANAGER)
        ifm = bindServiceBlocking("com.heytap.accessory.action.FRAMEWORK_MANAGER", FW_SERVICE_CLS, I_FRAMEWORK_MANAGER)
        if (ifl == null || ifm == null) {
            return Outcome(false, "无法绑定 Accessory Framework 服务（文件=${ifl != null}, 框架=${ifm != null}）", snapshot(), authStateAction)
        }

        val deathClass = Class.forName("com.heytap.accessory.api.IDeathCallback", false, cl)
        val indClass = Class.forName("com.heytap.accessory.api.IServiceConnectionIndicationCallback", false, cl)
        val connCbClass = Class.forName("com.heytap.accessory.api.IServiceConnectionCallback", false, cl)
        val chanCbClass = Class.forName("com.heytap.accessory.api.IServiceChannelCallback", false, cl)
        val peerCbClass = Class.forName("com.heytap.accessory.api.IPeerAgentCallback", false, cl)

        val authRet = call(ifm, "handleAuthentication", arrayOf(Int::class.javaPrimitiveType!!), 0)
        record("handleAuthentication -> $authRet")
        val connBundle = call(
            ifm, "makeFrameworkConnection",
            arrayOf(Int::class.javaPrimitiveType!!, String::class.java, deathClass, Int::class.javaPrimitiveType!!, indClass),
            0, context.packageName,
            proxy(deathClass, DeathBinder(context.packageName)),
            0,
            proxy(indClass, CbBinder("com.heytap.accessory.api.IServiceConnectionIndicationCallback", null, null)),
        )
        if (connBundle is Bundle) {
            record("makeFrameworkConnection 回调 keys=${connBundle.keySet()}")
            val cid = connBundle.get("clientId")
            clientId = when (cid) {
                is Long -> cid
                is Int -> cid.toLong()
                else -> -1L
            }
        }
        if (clientId < 0) {
            return Outcome(false, "框架连接失败（未拿到 clientId）；确认手机为 OPPO/一加/真我 且 OPPO 健康已安装", snapshot(), authStateAction)
        }
        record("框架已连接 clientId=$clientId")

        myFtAgentId = parseInt(call(ifm, "getAgentId", arrayOf(Long::class.javaPrimitiveType!!, String::class.java, String::class.java), clientId, context.packageName, MY_FT_AGENT))
        mySvcAgentId = parseInt(call(ifm, "getAgentId", arrayOf(Long::class.javaPrimitiveType!!, String::class.java, String::class.java), clientId, context.packageName, MY_SVC_AGENT))
        healthFtAgent = parseInt(call(ifm, "getAgentId", arrayOf(Long::class.javaPrimitiveType!!, String::class.java, String::class.java), clientId, HEALTH_PKG, LAUNCHER_FT_AGENT))
        record("agentId: 本机文件=$myFtAgentId 本机服务=$mySvcAgentId 健康表盘=$healthFtAgent")

        findPeer(myFtAgentId, true, peerCbClass)
        findPeer(mySvcAgentId, false, peerCbClass)
        if (liveAccId <= 0 || ftPeer == null || svcPeer == null) {
            return Outcome(false, "未发现已连接的手表：请确认手表蓝牙在线、亮屏并靠近手机", snapshot(), authStateAction)
        }

        // optional peer-agent authentication (the framework also runs a type 5/6 auth handshake)
        try {
            val authCbClass = Class.forName("com.heytap.accessory.api.IPeerAgentAuthCallback", false, cl)
            val authLatch = CountDownLatch(1)
            val authBinder = CbBinder(
                "com.heytap.accessory.api.IPeerAgentAuthCallback",
                { b ->
                    record("SVC 对端认证回调 keys=${b?.keySet()}")
                    if (b != null) record("  认证回调内容=${b.toString().take(240)}")
                    authLatch.countDown()
                },
                null,
            )
            val txId = try {
                svcPeer?.javaClass?.getMethod("getTransactionId")?.invoke(svcPeer) as? Long ?: 0L
            } catch (_: Throwable) {
                0L
            }
            val authRet = call(
                ifm, "authenticatePeerAgent",
                arrayOf(Long::class.javaPrimitiveType!!, String::class.java, svcPeer!!.javaClass, authCbClass, Long::class.javaPrimitiveType!!),
                clientId, mySvcAgentId.toString(), svcPeer, proxy(authCbClass, authBinder), txId,
            )
            record("authenticatePeerAgent(SVC) 返回=$authRet (transactionId=$txId)")
            if (authRet == 0) {
                val ok = authLatch.await(8, TimeUnit.SECONDS)
                if (!ok) record("authenticatePeerAgent 8s 内无回调")
            }
        } catch (t: Throwable) {
            record("authenticatePeerAgent 异常：${t.message}")
        }

        // framework keeps the pending request for profile timeout + 10s (10s profile => ~20s)
        connectPeer(mySvcAgentId, svcPeer, "SVC", connCbClass, chanCbClass, 25)
        if (svcConnId == null) record("SVC 25s 内无 SC 响应，继续建立 FT 通道")
        connectPeer(myFtAgentId, ftPeer, "FT", connCbClass, chanCbClass, 15)
        if (svcConnId == null) {
            // clear the stale pending record of the local agent before retrying once
            call(ifm, "cleanupAgent", arrayOf(Long::class.javaPrimitiveType!!, String::class.java), clientId, mySvcAgentId.toString())
            record("已清理 SVC 本地代理残留状态，重试 SVC 通道")
            Thread.sleep(1000)
            connectPeer(mySvcAgentId, svcPeer, "SVC", connCbClass, chanCbClass, 25)
        }
        val ctrlConn = svcConnId ?: ftConnId
        if (ctrlConn == null) {
            return Outcome(false, "表盘控制通道建立失败（SVC/FT 均未收到 connectionId）：请保持手表亮屏靠近手机后重试", snapshot(), authStateAction)
        }
        if (svcConnId == null) record("⚠ SVC 仍不可用，改用 FT 通道发送 AskStatus（表端可能不会注册表盘）")
        record("通道就绪 svcConn=$svcConnId ftConn=$ftConnId ctrl=$ctrlConn")

        // AskStatus (cid=15): tell the watch a face file of wfLen bytes with uid is coming
        val proto = buildAskStatusProto(uniqueId, wfLen.toInt())
        val payloadLen = proto.size + 1
        val frame = ByteArray(HEADER_LEN + payloadLen + FOOTER_LEN)
        frame[HEADER_LEN] = 15
        System.arraycopy(proto, 0, frame, HEADER_LEN + 1, proto.size)
        val sendRet = call(
            ifm, "send",
            arrayOf(Long::class.javaPrimitiveType!!, String::class.java, Long::class.javaPrimitiveType!!, ByteArray::class.java, Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
            clientId, ctrlConn, 1L, frame, false, payloadLen, HEADER_LEN, 3,
        )
        record("AskStatus send(${if (svcConnId != null) "SVC" else "FT"} 通道) 返回=$sendRet")
        Thread.sleep(2000)

        record("开始传输 ${info.name.ifEmpty { wireFileName }} (${raw.size} 字节)")
        val sent = pushBin(uri)
        if (!sent) {
            return Outcome(false, "表盘文件传输失败：请保持手表亮屏靠近手机后重试", snapshot(), authStateAction)
        }
        record("传输完成，等待手表校验安装")
        Thread.sleep(8000)
        return Outcome(
            true,
            "已推送到手表。请在手表上长按当前表盘，在列表里找到「${info.name.ifEmpty { "新表盘" }}」并切换；若没看到请确认手表已亮屏并稍等片刻。",
            snapshot(), authStateAction,
        )
    }

    private fun releaseOaf() {
        try {
            if (svcConnId != null) call(ifm, "closeServiceConnection", arrayOf(Long::class.javaPrimitiveType!!, String::class.java), clientId, svcConnId)
            if (ftConnId != null) call(ifm, "closeServiceConnection", arrayOf(Long::class.javaPrimitiveType!!, String::class.java), clientId, ftConnId)
            if (clientId > 0) {
                // drop pending connection records / cached peer state for our local agents
                if (mySvcAgentId > 0) call(ifm, "cleanupAgent", arrayOf(Long::class.javaPrimitiveType!!, String::class.java), clientId, mySvcAgentId.toString())
                if (myFtAgentId > 0) call(ifm, "cleanupAgent", arrayOf(Long::class.javaPrimitiveType!!, String::class.java), clientId, myFtAgentId.toString())
                call(ifm, "tearFrameworkConnection", arrayOf(Long::class.javaPrimitiveType!!), clientId)
            }
        } catch (_: Throwable) {
        }
    }
}
