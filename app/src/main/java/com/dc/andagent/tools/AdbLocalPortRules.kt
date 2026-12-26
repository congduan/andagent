package com.dc.andagent.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * R102：本机 loopback ADB 自提权纯规则（纯 JVM，不触碰 Android Settings）。
 *
 * 用于 adb_local_port 工具：读取本机无线调试主端口（Settings.Secure
 * `adb_wireless_debugging_port`）与 adb 调试开关后，给出可用性与中英双语步骤指引。
 * 读不到端口（-1/0）时如实判定不可用并引导用户手动读取，绝不伪造端口号。
 */
object AdbLocalPortRules {
    const val TOOL = "adb_local_port"
    const val BACKEND = "loopback-adb"
    const val LOOPBACK_HOST = "127.0.0.1"
    const val KEY_WIRELESS_PORT = "adb_wireless_debugging_port"
    const val KEY_ADB_ENABLED = "adb_enabled"

    /** 端口有效（1..65535）即视为本机 loopback ADB 可用。 */
    fun isAvailable(port: Int): Boolean = port in 1..65535

    /** 双语引导：端口有效（isAvailable）写入实际端口；无效时引导开启无线调试并手动读端口，不编造端口。 */
    fun guidance(port: Int): String = if (isAvailable(port)) {
        "已检测到本机无线调试端口 $port：本机 ADB 自提权可用，连接 127.0.0.1:$port（Android 11+ 无线调试，首次先用 adb_pair 配对，再 adb_connect(host=\"127.0.0.1\", port=$port)）。\n" +
            "Detected local Wireless debugging port $port: on-device ADB is available, connect 127.0.0.1:$port (Android 11+ Wireless debugging; pair first with adb_pair, then adb_connect(host=\"127.0.0.1\", port=$port))."
    } else {
        "需要 Android 11+ 无线调试（本机 ADB 自提权，无需 root）：设置→开发者选项→无线调试→开启，然后在「无线调试」页读取主端口并手动传入（当前未检测到端口，不伪造端口号）。\n" +
            "Requires Android 11+ Wireless debugging (on-device ADB, no root): Settings → Developer options → Wireless debugging → On, then read the main port on the Wireless debugging page and pass it manually (no port detected now; no port is fabricated)."
    }

    /** 恰好 5 条双语步骤：开启 → 首次配对 → 连接 → 验证 → 以 shell(2000) 执行系统级操作。 */
    fun steps(port: Int): List<String> {
        val ok = isAvailable(port)
        val zhPort = if (ok) port.toString() else "<主端口>"
        val enPort = if (ok) port.toString() else "<main port>"
        return listOf(
            "1. 开启：设置→开发者选项→无线调试（Android 11+，无需 root）。\n   Enable: Settings → Developer options → Wireless debugging (Android 11+, no root).",
            "2. 首次配对：adb_pair(host=\"127.0.0.1\", pairing_port=<无线调试「使用配对码配对设备」弹窗里的配对端口>, pairing_code=<6 位配对码>)。\n   First pair: adb_pair(host=\"127.0.0.1\", pairing_port=<pairing port shown in the \"Pair device with pairing code\" dialog>, pairing_code=<6-digit code>).",
            "3. 连接：adb_connect(host=\"127.0.0.1\", port=$zhPort)。\n   Connect: adb_connect(host=\"127.0.0.1\", port=$enPort).",
            "4. 验证：adb_shell(target=\"127.0.0.1:$zhPort\", command=\"id\")，确认返回 uid=2000(shell)。\n   Verify: adb_shell(target=\"127.0.0.1:$enPort\", command=\"id\") and confirm it returns uid=2000(shell).",
            "5. 之后用 adb_shell 以 shell(2000) 身份执行系统级操作（如 pm grant / appops set / settings put）；这是本机自连，非 root，部分操作仍需系统签名权限，失败时按错误如实回报。\n   Then use adb_shell as shell(2000) for system-level operations (e.g. pm grant / appops set / settings put). This is a local loopback connection, not root; some operations still need system signature permissions — report failures honestly.",
        )
    }

    /** 固定字段 JSON：backend/available/port/adbEnabled/detail/steps（port/adbEnabled 原值回显）。 */
    fun statusJson(port: Int, adbEnabled: Int): String {
        val available = isAvailable(port)
        val detail = if (available) {
            "已检测到本机无线调试端口 $port：本机 ADB 自提权可用（首次 adb_pair(127.0.0.1, 配对端口, 配对码) → adb_connect(127.0.0.1, $port) → adb_shell）。\n" +
                "Local Wireless debugging port $port detected: on-device ADB is available (first adb_pair(127.0.0.1, pairing port, pairing code) → adb_connect(127.0.0.1, $port) → adb_shell)."
        } else guidance(port)
        return buildJsonObject {
            put("backend", BACKEND)
            put("available", available)
            put("port", port)
            put("adbEnabled", adbEnabled)
            put("detail", detail)
            put("steps", buildJsonArray { steps(port).forEach { add(JsonPrimitive(it)) } })
        }.toString()
    }
}
