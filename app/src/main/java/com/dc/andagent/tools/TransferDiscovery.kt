package com.dc.andagent.tools

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Collections
import java.net.Inet4Address
import java.net.InetAddress

/**
 * R81b-①: transfer_discover 的纯 JVM 编解码核心（不依赖 Android API）。
 * 只处理服务名/TXT 元数据（设备名、协议版本、端口），绝不承载配对码或长期令牌。
 */
object TransferDiscoveryCodec {
    const val SERVICE_TYPE = "_andagent._tcp."
    const val DEFAULT_TIMEOUT_MS = 4000
    const val MIN_TIMEOUT_MS = 1000
    const val MAX_TIMEOUT_MS = 15000
    const val MAX_DEVICE_NAME_CHARS = 64
    const val MAX_SERVICE_NAME_CHARS = 48
    const val MAX_TXT_VALUE_BYTES = 255
    const val MAX_PEER_NAME_CHARS = 64
    const val MAX_PEER_SERVICE_CHARS = 64
    /** 仅本协议已知键，其余对端 TXT 一律丢弃。 */
    val PEER_TXT_KEYS = setOf("proto", "name", "v")

    private const val SERVICE_PREFIX = "andagent-"
    private const val FALLBACK_SERVICE_NAME = "andagent-device"
    private const val PROTO = "andagent-transfer/1"
    private const val PROTO_PREFIX = "andagent-transfer/"

    /** 逐字符清洗：所有空白（含 U+001C..U+001F 等 Java 认为是空白但正则 \s 不匹配的
     *  分隔符）折叠为单个空格并去首尾，其余 ISO 控制字符直接删除。 */
    private fun cleanText(raw: String): String {
        val sb = StringBuilder()
        var pendingSpace = false
        for (ch in raw) {
            if (ch.isWhitespace() || Character.isSpaceChar(ch)) {
                if (sb.isNotEmpty()) pendingSpace = true
                continue
            }
            if (ch.isISOControl()) continue
            if (pendingSpace) {
                sb.append(' ')
                pendingSpace = false
            }
            sb.append(ch)
        }
        return sb.toString()
    }

    /** 去控制字符、折叠连续空白为单空格、trim、最长 64 字符；空则回退 AndAgent。 */
    fun sanitizeDeviceName(raw: String?): String {
        if (raw == null) return "AndAgent"
        val truncated = truncateChars(cleanText(raw), MAX_DEVICE_NAME_CHARS)
        return truncated.ifEmpty { "AndAgent" }
    }

    /** 固定前缀 andagent- 的纯 ASCII 服务名；无空白、≤48、幂等。 */
    fun advertisedServiceName(deviceName: String?): String {
        val sanitized = sanitizeDeviceName(deviceName)
        var slug = buildString {
            for (ch in sanitized) {
                append(if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') ch else '-')
            }
        }.replace(Regex("-+"), "-").trim('-').lowercase()
        if (slug.isEmpty() || slug == "andagent") return FALLBACK_SERVICE_NAME
        // 幂等：已经带固定前缀的不再重复叠加。
        var full = if (slug.startsWith(SERVICE_PREFIX)) slug else SERVICE_PREFIX + slug
        full = full.take(MAX_SERVICE_NAME_CHARS).trimEnd('-')
        if (!full.startsWith(SERVICE_PREFIX) || full.length <= SERVICE_PREFIX.length) {
            return FALLBACK_SERVICE_NAME
        }
        return full
    }

    /** 去控制字符（保留普通空白）、折叠连续空白、trim、按码点截断到 maxChars。 */
    fun sanitizePeerText(raw: String?, maxChars: Int): String {
        if (raw == null || maxChars <= 0) return ""
        return truncateChars(cleanText(raw), maxChars)
    }

    /** 白名单过滤 + 值清洗：只保留 PEER_TXT_KEYS；proto ≤32、name ≤64 字符且 ≤255 字节、v ≤8；空值丢弃。 */
    fun sanitizePeerAttrs(raw: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in PEER_TXT_KEYS) {
            val value = raw[key] ?: continue
            val safe = when (key) {
                "proto" -> sanitizePeerText(value, 32)
                "name" -> truncateUtf8Bytes(sanitizePeerText(value, MAX_PEER_NAME_CHARS), MAX_TXT_VALUE_BYTES)
                "v" -> sanitizePeerText(value, 8)
                else -> ""
            }
            if (safe.isNotEmpty()) out[key] = safe
        }
        return out
    }

    /** 解析回调字段 + 发现阶段信息合成 Endpoint；host/port/serviceName/attrs 均清洗。 */
    fun endpointFromResolved(
        foundServiceName: String?,
        foundPort: Int,
        resolvedHost: String?,
        resolvedPort: Int,
        resolvedServiceName: String?,
        attrs: Map<String, String>,
        localIps: Set<String>,
        localPort: Int,
    ): Endpoint? {
        val host = resolvedHost?.takeIf { it.isNotBlank() }
        val port = if (resolvedPort in 1024..65535) resolvedPort else foundPort
        val rawServiceName = resolvedServiceName?.takeIf { it.isNotBlank() }
            ?: foundServiceName?.takeIf { it.isNotBlank() }
            ?: ""
        val serviceName = sanitizePeerText(rawServiceName, MAX_PEER_SERVICE_CHARS)
        val safeAttrs = sanitizePeerAttrs(attrs)
        return toEndpoint(serviceName, host, port, safeAttrs, localIps, localPort)
    }

    /** 广播用 TXT：仅 proto/name/v，不含任何凭据。 */
    fun txtFor(deviceName: String?): Map<String, String> {
        val name = truncateUtf8Bytes(sanitizeDeviceName(deviceName), MAX_DEVICE_NAME_CHARS)
        return mapOf(
            "proto" to PROTO,
            "name" to name,
            "v" to "1",
        )
    }

    /** 每个 value 截断到 ≤255 UTF-8 字节。 */
    fun encodeTxt(attrs: Map<String, String>): Map<String, ByteArray> =
        attrs.mapValues { (_, v) ->
            truncateUtf8Bytes(v, MAX_TXT_VALUE_BYTES).toByteArray(StandardCharsets.UTF_8)
        }

    /** 容错解码：非法 UTF-8 用替换字符，空 key/value 跳过，key trim，不抛异常。 */
    fun decodeTxt(raw: Map<String, ByteArray>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in raw) {
            val key = runCatching { rawKey.trim() }.getOrNull().orEmpty()
            if (key.isEmpty()) continue
            val value = runCatching { String(rawValue, StandardCharsets.UTF_8) }.getOrElse { "" }
            if (value.isEmpty()) continue
            out[key] = value
        }
        return out
    }

    fun isAndagentProto(proto: String?): Boolean = proto?.startsWith(PROTO_PREFIX) == true

    fun isSupportedProto(proto: String?): Boolean = proto == PROTO

    /** host 含 `:`（IPv6）时加方括号；已带方括号不重复加。 */
    fun urlFor(host: String, port: Int): String {
        val h = when {
            host.startsWith("[") -> host
            host.contains(':') -> "[$host]"
            else -> host
        }
        return "http://$h:$port"
    }

    data class Endpoint(
        val serviceName: String,
        val name: String,
        val host: String,
        val port: Int,
        val proto: String,
        val txt: Map<String, String>,
        val self: Boolean,
    )

    /** 去方括号、去 `%zone` 后缀并小写；仅做字面量规范化，不做 DNS 解析。 */
    private fun literalForm(raw: String): String {
        var s = raw.trim()
        if (s.length >= 2 && s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length - 1).trim()
        }
        s = s.substringBefore('%')
        return s.lowercase()
    }

    private fun isIpv4Literal(s: String): Boolean {
        val parts = s.split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            if (p.isEmpty() || p.length > 3) return false
            if (!p.all { it in '0'..'9' }) return false
            val v = p.toIntOrNull() ?: return false
            if (v !in 0..255) return false
        }
        return true
    }

    /** 仅接受十六进制/冒号与末尾可选内嵌 IPv4 的合法 IPv6 字面量（允许 ::）。 */
    private fun isIpv6Literal(raw: String): Boolean {
        if (raw.isEmpty() || !raw.contains(':')) return false
        var s = raw
        val lastColon = s.lastIndexOf(':')
        if (s.contains('.')) {
            val tail = s.substring(lastColon + 1)
            if (!isIpv4Literal(tail)) return false
            s = s.substring(0, lastColon + 1) + "0:0"
        }
        if (!s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' }) return false
        val doubleColon = s.indexOf("::")
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 1) >= 0) return false
        val hasCompression = doubleColon >= 0
        val groups = if (hasCompression) {
            val left = s.substring(0, doubleColon)
            val right = s.substring(doubleColon + 2)
            val leftGroups = if (left.isEmpty()) emptyList() else left.split(':')
            val rightGroups = if (right.isEmpty()) emptyList() else right.split(':')
            leftGroups + rightGroups
        } else {
            s.split(':')
        }
        if (groups.any { it.isEmpty() || it.length > 4 }) return false
        return if (hasCompression) groups.size <= 7 else groups.size == 8
    }

    private fun parseNumericLiteral(form: String): InetAddress? {
        if (!isIpv4Literal(form) && !isIpv6Literal(form)) return null
        return runCatching { InetAddress.getByName(form) }.getOrNull()
    }

    /** 仅对数字 IP 字面量解析（绝不触发 DNS）；未指定地址（0.0.0.0 / :: 各种写法）返回 true。 */
    internal fun isUnspecifiedHost(raw: String): Boolean {
        val form = literalForm(raw)
        if (form.isEmpty()) return false
        val parsed = parseNumericLiteral(form) ?: return false
        return parsed.isAnyLocalAddress
    }

    /**
     * 统一地址 key：合法 IPv4/IPv6 字面量按 4/16 字节输出（v4:1.2.3.4 / v6:<32 hex>），
     * 压缩/展开/方括号/zone/大小写写法等价；非字面量回退为去空白小写字符串。
     */
    internal fun canonicalHostKey(raw: String): String {
        val form = literalForm(raw)
        if (form.isNotEmpty()) {
            val parsed = parseNumericLiteral(form)
            if (parsed != null) {
                val bytes = parsed.address
                if (bytes.size == 4) {
                    return "v4:" + bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
                }
                if (bytes.size == 16) {
                    val hex = "0123456789abcdef"
                    val sb = StringBuilder(35)
                    sb.append("v6:")
                    for (b in bytes) {
                        val v = b.toInt() and 0xFF
                        sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
                    }
                    return sb.toString()
                }
            }
        }
        return form.filterNot { it.isWhitespace() }
    }

    fun toEndpoint(
        serviceName: String?,
        host: String?,
        port: Int,
        attrs: Map<String, String>,
        localIps: Set<String>,
        localPort: Int,
    ): Endpoint? {
        val h = host?.trim().orEmpty()
        if (h.isEmpty()) return null
        if (isUnspecifiedHost(h)) return null
        if (port !in 1024..65535) return null
        val safeAttrs = sanitizePeerAttrs(attrs)
        val svc = sanitizePeerText(serviceName, MAX_PEER_SERVICE_CHARS)
        val name = sanitizePeerText(safeAttrs["name"], MAX_PEER_NAME_CHARS).ifEmpty {
            svc.ifEmpty { sanitizePeerText(h, MAX_PEER_NAME_CHARS) }
        }
        val proto = safeAttrs["proto"].orEmpty()
        val self = localPort > 0 && port == localPort &&
            canonicalHostKey(h) in localIps.mapTo(HashSet()) { canonicalHostKey(it) }
        return Endpoint(
            serviceName = svc,
            name = name,
            host = h,
            port = port,
            proto = proto,
            txt = safeAttrs,
            self = self,
        )
    }

    /** 按规范化 host:port 去重（同 key 优先保留非 self），结果按 name/host/port 排序。 */
    fun dedupe(endpoints: List<Endpoint>): List<Endpoint> {
        val chosen = LinkedHashMap<String, Endpoint>()
        for (e in endpoints) {
            val key = canonicalHostKey(e.host) + ":" + e.port
            val prev = chosen[key]
            if (prev == null) {
                chosen[key] = e
            } else if (prev.self && !e.self) {
                chosen[key] = e
            }
        }
        return chosen.values.sortedWith(
            compareBy({ it.name.lowercase() }, { it.host }, { it.port }),
        )
    }

    private fun truncateChars(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        val sb = StringBuilder()
        var count = 0
        var i = 0
        while (i < s.length && count < maxChars) {
            val cp = s.codePointAt(i)
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
            count++
        }
        return sb.toString()
    }

    /** 按码点截断到 ≤maxBytes UTF-8 字节，不会截出半个字符。 */
    private fun truncateUtf8Bytes(s: String, maxBytes: Int): String {
        if (s.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return s
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val bytes = String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8).size
            if (used + bytes > maxBytes) break
            sb.appendCodePoint(cp)
            used += bytes
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}

/** 广播句柄抽象：生产走 NSD，测试可注入 fake。 */
interface TransferAdvertiserHandle {
    val registered: Boolean
    val serviceName: String?
    val error: String?
    fun start(deviceName: String, port: Int): Boolean
    fun stop()
}

/** 发现服务抽象：生产走 NSD，测试可注入 fake。 */
interface TransferDiscoveryService {
    fun scan(timeoutMs: Int): TransferScanResult
}

data class TransferScanResult(
    val endpoints: List<TransferDiscoveryCodec.Endpoint>,
    val errors: List<String>,
)

/** 广播注册代次状态机：过期代次的回调一律忽略，杜绝迟到回调复活已关闭的广播。 */
class TransferAdvertiseState {
    data class Snapshot(val generation: Long, val registered: Boolean, val serviceName: String?, val error: String?)

    private var generation: Long = 0
    private var registered: Boolean = false
    private var serviceName: String? = null
    private var error: String? = null

    @Synchronized fun begin(): Long {
        generation++
        registered = false
        serviceName = null
        error = null
        return generation
    }

    @Synchronized fun onRegistered(gen: Long, actualName: String?): Boolean {
        if (gen != generation) return false
        serviceName = actualName?.takeIf { it.isNotBlank() }
        registered = true
        error = null
        return true
    }

    @Synchronized fun onRegistrationFailed(gen: Long, err: String): Boolean {
        if (gen != generation) return false
        registered = false
        error = err
        return true
    }

    @Synchronized fun setError(gen: Long, err: String): Boolean {
        if (gen != generation) return false
        error = err
        return true
    }

    @Synchronized fun invalidate(gen: Long, err: String?): Boolean {
        if (gen != generation) return false
        generation++
        registered = false
        serviceName = null
        error = err
        return true
    }

    @Synchronized fun close(err: String? = null): Long {
        generation++
        registered = false
        serviceName = null
        error = err
        return generation
    }

    @Synchronized fun snapshot(): Snapshot = Snapshot(generation, registered, serviceName, error)
}

/** 经 Android NSD 广播 `_andagent._tcp.` 服务（只广播设备名/协议版本/端口）。 */
class NsdTransferAdvertiser(private val context: Context) : TransferAdvertiserHandle {
    private val nsd: NsdManager? = runCatching {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }.getOrNull()
    @Volatile private var listener: NsdManager.RegistrationListener? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    private val state = TransferAdvertiseState()

    /** 部分机型/系统策略下不持有组播锁注册成功也收不到查询包。 */
    @Synchronized private fun acquireMulticastLock() {
        releaseMulticastLock()
        val manager = runCatching {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull() ?: return
        val lock = runCatching {
            manager.createMulticastLock("andagent-transfer-advertise").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull() ?: return
        multicastLock = lock
    }

    @Synchronized private fun releaseMulticastLock() {
        val lock = multicastLock
        multicastLock = null
        if (lock != null) runCatching { lock.release() }
    }

    /** 统一走 API 21 起公开的 setAttribute(String, String)，写入失败返回 false。 */
    private fun applyTxt(info: NsdServiceInfo, attrs: Map<String, ByteArray>): Boolean = runCatching {
        for ((k, v) in attrs) info.setAttribute(k, String(v, StandardCharsets.UTF_8))
    }.isSuccess

    override val registered: Boolean get() = state.snapshot().registered
    override val serviceName: String? get() = state.snapshot().serviceName
    override val error: String? get() = state.snapshot().error

    override fun start(deviceName: String, port: Int): Boolean {
        stop()
        val manager = nsd
        val gen = state.begin()
        if (manager == null) {
            state.invalidate(gen, "nsd_unavailable")
            releaseMulticastLock()
            return false
        }
        acquireMulticastLock()
        var currentListener: NsdManager.RegistrationListener? = null
        return runCatching {
            val bindPort = port
            val info = NsdServiceInfo().apply {
                serviceName = TransferDiscoveryCodec.advertisedServiceName(deviceName)
                serviceType = TransferDiscoveryCodec.SERVICE_TYPE
                this.port = bindPort
            }
            val attrs = TransferDiscoveryCodec.encodeTxt(TransferDiscoveryCodec.txtFor(deviceName))
            if (!applyTxt(info, attrs)) {
                state.invalidate(gen, "set_attribute_failed")
                releaseMulticastLock()
                return false
            }
            val latch = CountDownLatch(1)
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    val actualName = serviceInfo.serviceName?.takeIf { it.isNotBlank() } ?: info.serviceName
                    if (!state.onRegistered(gen, actualName)) {
                        // 过期代次：撤销幽灵广播
                        runCatching { manager.unregisterService(this) }
                    }
                    latch.countDown()
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    // 仅注销通知，无需额外状态
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (state.onRegistrationFailed(gen, "registration_failed:$errorCode")) {
                        releaseMulticastLock()
                    }
                    latch.countDown()
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    state.setError(gen, "unregistration_failed:$errorCode")
                }
            }
            currentListener = l
            listener = l
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            val completed = try {
                latch.await(1500, TimeUnit.MILLISECONDS)
            } catch (ie: InterruptedException) {
                // 已提交的注册可能已完成：必须撤销并保留线程中断语义（二轮 review 必修③）
                Thread.currentThread().interrupt()
                state.invalidate(gen, "interrupted")
                releaseMulticastLock()
                runCatching { manager.unregisterService(l) }
                if (listener === l) listener = null
                return false
            }
            if (!completed) {
                state.invalidate(gen, "register_timeout")
                releaseMulticastLock()
                runCatching { manager.unregisterService(l) }
                if (listener === l) listener = null
                false
            } else {
                val ok = state.snapshot().registered
                if (!ok) releaseMulticastLock()
                ok
            }
        }.getOrElse { e ->
            state.invalidate(gen, e.javaClass.simpleName)
            releaseMulticastLock()
            // 异常可能发生在 registerService 已提交之后：按 currentListener 撤销，避免残留广播
            currentListener?.let { l ->
                runCatching { manager?.unregisterService(l) }
                if (listener === l) listener = null
            }
            false
        }
    }

    override fun stop() {
        releaseMulticastLock()
        val l = listener
        listener = null
        state.close()
        if (l != null) runCatching { nsd?.unregisterService(l) }
    }
}

/**
 * R81b-① review 必修①: resolveService 并发闸门（纯 JVM，便于单测）。
 * Android 10+ 同一客户端只允许一个在途 resolve，超时后残留的在途 resolve 会阻塞后续提交；
 * 用单个令牌串行化，跨 NsdTransferDiscovery 实例共享以覆盖扫描轮次之间的残留。
 */
class ResolveGate {
    private val lock = Any()
    private var current: CountDownLatch? = null

    /** 空闲则创建并返回新令牌；忙则返回 null。 */
    fun tryBegin(): CountDownLatch? {
        synchronized(lock) {
            if (current != null) return null
            val token = CountDownLatch(1)
            current = token
            return token
        }
    }

    /** 无在途立即 true；有则在途令牌在 timeoutMs 内完成则 true，否则 false。 */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val token = synchronized(lock) { current } ?: return true
        if (timeoutMs <= 0L) return token.count == 0L
        return try {
            token.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** 幂等：先清当前令牌（不误清后来者）再唤醒等待者，避免丢失唤醒。 */
    fun finish(token: CountDownLatch) {
        synchronized(lock) {
            if (current === token) current = null
        }
        token.countDown()
    }

    fun isBusy(): Boolean = synchronized(lock) { current != null }
}

/** 纯 JVM 等待工具：统一处理超时与中断恢复，便于单测。 */
object ResolveAwaits {
    const val DONE = 0
    const val TIMEOUT = 1
    const val INTERRUPTED = 2

    fun await(latch: CountDownLatch, timeoutMs: Long): Int = try {
        if (latch.await(maxOf(0L, timeoutMs), TimeUnit.MILLISECONDS)) DONE else TIMEOUT
    } catch (ie: InterruptedException) {
        Thread.currentThread().interrupt()
        INTERRUPTED
    }
}

/** 经 Android NSD 发现 `_andagent._tcp.` 服务并解析为 Endpoint。 */
class NsdTransferDiscovery(private val context: Context) : TransferDiscoveryService {
    private companion object {
        const val MAX_QUEUED_SERVICES = 32
        /** 跨 NsdTransferDiscovery 实例、跨扫描共享，串行化活动 resolve。 */
        val resolveGate = ResolveGate()
    }

    private val nsd: NsdManager? = runCatching {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }.getOrNull()

    /** 部分机型/系统策略下没有组播锁收不到 mDNS 多播响应。 */
    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null
        return runCatching {
            manager.createMulticastLock("andagent-transfer-discover").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    override fun scan(timeoutMs: Int): TransferScanResult {
        val timeout = timeoutMs.coerceIn(
            TransferDiscoveryCodec.MIN_TIMEOUT_MS,
            TransferDiscoveryCodec.MAX_TIMEOUT_MS,
        )
        return runCatching { scanInternal(timeout) }.getOrElse { e ->
            TransferScanResult(emptyList(), listOf("scan_error:" + e.javaClass.simpleName))
        }
    }

    private fun scanInternal(timeout: Int): TransferScanResult {
        val manager = nsd ?: return TransferScanResult(emptyList(), listOf("nsd_unavailable"))
        // 单调时钟：入口即记 deadline，started.await / poll / resolve 共用
        val deadline = nowMs() + timeout
        val errors: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val collected = mutableListOf<TransferDiscoveryCodec.Endpoint>()
        val queue = LinkedBlockingQueue<NsdServiceInfo>(MAX_QUEUED_SERVICES)
        val lock = acquireMulticastLock()
        val started = CountDownLatch(1)
        val overflowReported = AtomicBoolean(false)
        var startFailed = false
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                started.countDown()
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!queue.offer(serviceInfo)) {
                    if (overflowReported.compareAndSet(false, true)) {
                        errors += "queue_overflow"
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                // 发现结果不要求完整，忽略丢失事件
            }

            override fun onDiscoveryStopped(serviceType: String) {
                // 停止通知，无需处理
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                startFailed = true
                errors += "discover_failed:$errorCode"
                started.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                errors += "stop_failed:$errorCode"
            }
        }
        try {
            manager.discoverServices(
                TransferDiscoveryCodec.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
            val startWaitMs = minOf(1500L, maxOf(0L, deadline - nowMs()))
            val startResult = ResolveAwaits.await(started, startWaitMs)
            if (startResult == ResolveAwaits.INTERRUPTED) {
                errors += "scan_interrupted"
            } else {
                if (startResult == ResolveAwaits.TIMEOUT) {
                    if (started.count > 0 && !startFailed) errors += "discover_start_timeout"
                }
                val localIps = TransferHub.localInterfaceAddresses()
                val localPort = TransferHub.port
                while (true) {
                    val remaining = deadline - nowMs()
                    if (remaining <= 0) break
                    val polled = try {
                        queue.poll(remaining, TimeUnit.MILLISECONDS)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        errors += "scan_interrupted"
                        break
                    }
                    val info = polled ?: break
                    val resolved = resolveOne(manager, info, deadline, errors) ?: continue
                    val endpoint = TransferDiscoveryCodec.endpointFromResolved(
                        foundServiceName = info.serviceName,
                        foundPort = info.port,
                        resolvedHost = resolved.host,
                        resolvedPort = resolved.port,
                        resolvedServiceName = resolved.serviceName,
                        attrs = resolved.attrs,
                        localIps = localIps,
                        localPort = localPort,
                    )
                    if (endpoint == null) {
                        errors += "invalid_endpoint:" +
                            TransferDiscoveryCodec.sanitizePeerText(
                                info.serviceName,
                                TransferDiscoveryCodec.MAX_PEER_SERVICE_CHARS,
                            )
                    } else {
                        collected += endpoint
                    }
                }
            }
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }.onFailure { e ->
                errors += "stop_discovery_failed:" + e.javaClass.simpleName
            }
            runCatching { lock?.release() }
        }
        return TransferScanResult(
            TransferDiscoveryCodec.dedupe(collected),
            synchronized(errors) { errors.toList() },
        )
    }

    private data class ResolvedService(
        val host: String?,
        val port: Int,
        val serviceName: String?,
        val attrs: Map<String, String>,
    )

    private fun resolveOne(
        manager: NsdManager,
        info: NsdServiceInfo,
        deadline: Long,
        errors: MutableList<String>,
    ): ResolvedService? {
        val remaining = maxOf(0L, deadline - nowMs())
        if (!resolveGate.awaitIdle(minOf(1500L, remaining))) {
            errors += "resolve_busy"
            return null
        }
        val token = resolveGate.tryBegin() ?: run {
            errors += "resolve_busy"
            return null
        }
        val latch = CountDownLatch(1)
        var resolvedHost: String? = null
        var resolvedPort: Int = 0
        var resolvedServiceName: String? = null
        var resolvedAttrs: Map<String, String> = emptyMap()
        var failedCode: Int? = null
        var cancelled = false
        var resolveListener: NsdManager.ResolveListener? = null
        val requested = runCatching {
            val l = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    failedCode = errorCode
                    resolveGate.finish(token)
                    latch.countDown()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    resolvedHost = hostOf(serviceInfo)
                    resolvedPort = serviceInfo.port
                    resolvedServiceName = serviceInfo.serviceName
                    resolvedAttrs = TransferDiscoveryCodec.decodeTxt(serviceInfo.attributes.orEmpty())
                    resolveGate.finish(token)
                    latch.countDown()
                }

                override fun onResolutionStopped(serviceInfo: NsdServiceInfo) {
                    cancelled = true
                    resolveGate.finish(token)
                    latch.countDown()
                }
            }
            resolveListener = l
            manager.resolveService(info, l)
        }.isSuccess
        if (!requested) {
            resolveGate.finish(token)
            errors += "resolve_failed:exception"
            return null
        }
        val waitMs = minOf(1500L, maxOf(0L, deadline - nowMs()))
        when (ResolveAwaits.await(latch, waitMs)) {
            ResolveAwaits.INTERRUPTED -> {
                errors += "resolve_interrupted"
                // 不在此 finish(token)：取消失败时仍占用客户端槽位，等真实终结回调。
                if (Build.VERSION.SDK_INT >= 34) {
                    resolveListener?.let { l -> runCatching { manager.stopServiceResolution(l) } }
                }
                return null
            }
            ResolveAwaits.TIMEOUT -> {
                errors += "resolve_failed:timeout"
                // 不在此 finish(token)：等真实终结回调（API 34 onResolutionStopped/onResolveFailed），
                // 否则残留 resolve 仍占客户端槽位，后续 awaitIdle 会拒绝或继续等待。
                if (Build.VERSION.SDK_INT >= 34) {
                    resolveListener?.let { l -> runCatching { manager.stopServiceResolution(l) } }
                }
                return null
            }
        }
        if (cancelled) {
            resolveGate.finish(token)
            errors += "resolve_failed:cancelled"
            return null
        }
        failedCode?.let {
            resolveGate.finish(token)
            errors += "resolve_failed:$it"
            return null
        }
        val host = resolvedHost
        if (host.isNullOrBlank()) {
            resolveGate.finish(token)
            errors += "resolve_failed:no_host"
            return null
        }
        return ResolvedService(host, resolvedPort, resolvedServiceName, resolvedAttrs)
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000

    private fun hostOf(info: NsdServiceInfo): String? =
        if (Build.VERSION.SDK_INT >= 34) {
            val addrs = info.hostAddresses.filterNotNull().filter { !it.isAnyLocalAddress }
            (addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull())?.hostAddress
        } else {
            legacyHostAddress(info)
        }

    @Suppress("DEPRECATION")
    private fun legacyHostAddress(info: NsdServiceInfo): String? =
        info.host?.takeIf { !it.isAnyLocalAddress }?.hostAddress
}
