package com.dc.andagent.tools

import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.dc.andagent.state.ExternalStateStore
import com.dc.andagent.ui.SettingsStore
import java.io.File

/**
 * R81a 必修①: transfer_trust 命名空间（self_token / peer token）与 secure 同口径隔离，
 * 通用 KV 工具、备份导入导出与外部状态快照都不得读出或落盘互传凭据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransferCredentialIsolationTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val token = "0123456789abcdef".repeat(4)

    private fun s(v: String) = JsonPrimitive(v)
    private fun obj(vararg pairs: Pair<String, JsonElement>) = JsonObject(pairs.toMap())

    private fun seedTrust(store: KvStore = KvStore(app)) {
        store.set(TransferCodec.NS_TRUST, TransferCodec.KEY_SELF_TOKEN, JsonPrimitive(token))
        // KvStore 键名正则不含 ':'，peer 记录必须经生产适配器 KvTransferStore 写入
        // （逻辑键 peer:desk → 底层合法键 peer__desk）。
        val adapter = KvTransferStore(store, TransferCodec.NS_TRUST)
        val peer = TransferCodec.TransferPeer("desk", "192.168.1.9", token, 123L)
        adapter.writeJson(TransferCodec.peerKey("desk"), TransferCodec.encodePeer(peer))
        store.set("notes", "title", JsonPrimitive("hello"))
        assertNotNull(store.get(TransferCodec.NS_TRUST, "peer__desk"))
        // KvStore 键名正则不允许 ':'，因此直接以 "peer:desk" 读必然抛 IllegalArgumentException
        // （保留「带冒号键写不进 KV」这一验证意图，不再期待返回 null）。
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            store.get(TransferCodec.NS_TRUST, "peer:desk")
        }
        assertEquals(listOf(TransferCodec.peerKey("desk")), adapter.keys(TransferCodec.PEER_KEY_PREFIX))
        assertEquals(peer, TransferCodec.decodePeer(adapter.readJson(TransferCodec.peerKey("desk"))))
    }

    @Test fun genericKvToolsDenyTransferTrustReadsAndWrites() = runBlocking {
        seedTrust()
        for (tool in listOf("kv_get", "kv_set", "kv_delete", "kv_keys", "kv_clear")) {
            val args = obj(
                "namespace" to s(TransferCodec.NS_TRUST),
                "key" to s(TransferCodec.KEY_SELF_TOKEN),
                "value_json" to s("\"evil\""),
                "confirm" to JsonPrimitive(true),
            )
            assertEquals("tool=$tool", KV_SECURE_DENIED_ERROR, KvTool(app, tool).execute(args))
            // Even the front-end bridge's secure/engines exception must not unlock transfer_trust.
            assertEquals(
                "tool=$tool bridge",
                KV_SECURE_DENIED_ERROR,
                KvTool(app, tool).executeWithSecureAccess(args) { it == "engines" },
            )
        }
        // Underlying KV really holds the token, and bridge policy did not leak it.
        assertEquals(JsonPrimitive(token), KvStore(app).get(TransferCodec.NS_TRUST, TransferCodec.KEY_SELF_TOKEN))
    }

    @Test fun exportAllAndNamespacesNeverExposeTransferTrust() = runBlocking {
        seedTrust()
        val all = KvTool(app, "kv_export").execute(obj())
        assertFalse(all.contains(TransferCodec.NS_TRUST))
        assertFalse(all.contains(token))
        assertEquals(
            KV_SECURE_DENIED_ERROR,
            KvTool(app, "kv_export").execute(obj("namespace" to s(TransferCodec.NS_TRUST))),
        )
        val ns = KvTool(app, "kv_namespaces").execute(obj())
        assertFalse(ns.contains(TransferCodec.NS_TRUST))
        assertTrue(ns.contains("notes"))
    }

    @Test fun importRejectsTransferTrustRecords() {
        val payload = buildJsonObject {
            put("ok", true)
            put("scope", "all")
            put("count", 1)
            put("exportedAt", 1L)
            put("namespaces", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("namespace", TransferCodec.NS_TRUST)
                    put("items", buildJsonObject {
                        put(TransferCodec.KEY_SELF_TOKEN, buildJsonObject { put("v", token) })
                    })
                })
            })
        }.toString()
        val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            KvStore.parseBackup(payload)
        }
        assertTrue(error.message?.contains("不允许导入备份") == true)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            KvStore(app).importJson(payload)
        }
        assertNull(KvStore(app).get(TransferCodec.NS_TRUST, "other_token"))
    }

    @Test fun externalSnapshotSkipsTransferTrust() {
        seedTrust()
        val settings = SettingsStore(app)
        settings.model = "before"
        val store = ExternalStateStore(app, settings)
        assertTrue(store.syncNow().startsWith("已备份"))

        val root = Regex("\"path\":\"([^\"]*)\"").find(store.statusJson())?.groupValues?.getOrNull(1)
        val snapshot = root?.let { File(File(it, "snapshot"), "kv/transfer_trust.json") }
        assertNotNull("应能定位快照根目录", snapshot)
        assertFalse("外部快照不得包含 transfer_trust.json", snapshot!!.exists())
        // Also verify the token did not leak into any snapshot file under kv/.
        val kvDir = snapshot.parentFile
        assertNotNull(kvDir)
        for (file in kvDir!!.listFiles().orEmpty()) {
            assertFalse("快照文件 ${file.name} 泄漏了互传令牌", file.readText().contains(token))
        }
    }

    @Test fun isProtectedNamespaceCoversSecureAndTransferTrust() {
        assertTrue(KvStore.isProtectedNamespace("secure"))
        assertTrue(KvStore.isProtectedNamespace("transfer_trust"))
        assertFalse(KvStore.isProtectedNamespace("default"))
        assertEquals(setOf("transfer_trust"), KvStore.PROTECTED_NAMESPACES)
    }
}
