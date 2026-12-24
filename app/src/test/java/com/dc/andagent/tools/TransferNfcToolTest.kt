package com.dc.andagent.tools

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** R81b-②: transfer_nfc_write / transfer_nfc_read 工具层测试（注入 FakeNfcOfferIo，不触碰真实 NFC）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransferNfcToolTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    private class FakeNfcOfferIo : NfcOfferIo {
        var availability: String? = null
        var writeResult: NfcWriteResult = NfcWriteResult.Ok(128, "A1B2C3D4")
        var readResult: NfcReadResult = NfcReadResult.Err("timeout", "no read configured")
        val writtenPayloads = mutableListOf<String>()
        var writes = 0
        var gate: CompletableDeferred<Unit>? = null
        var entered = CompletableDeferred<Unit>()

        override fun availabilityError(): String? = availability

        override suspend fun writeMimePayload(
            payload: String,
            guarded: ((() -> NfcWriteResult) -> NfcWriteResult)?,
        ): NfcWriteResult {
            entered.complete(Unit)
            gate?.await()
            val block = {
                writes++
                writtenPayloads += payload
                writeResult
            }
            return guarded?.invoke(block) ?: block()
        }

        override suspend fun readReadJson(): NfcReadResult = readResult
    }

    private class FakeAdvertiser : TransferAdvertiserHandle {
        override var registered: Boolean = false
        override var serviceName: String? = null
        override var error: String? = null

        override fun start(deviceName: String, port: Int): Boolean {
            registered = true
            serviceName = TransferDiscoveryCodec.advertisedServiceName(deviceName)
            return true
        }

        override fun stop() {
            registered = false
        }
    }

    private fun clearPeers() {
        val store = KvTransferStore(KvStore(app), TransferCodec.NS_TRUST)
        store.keys(TransferCodec.PEER_KEY_PREFIX).forEach { store.deleteJson(it) }
    }

    @Before
    fun setUp() {
        TransferHub.stop()
        NfcTagCache.clear()
        clearPeers()
    }

    @After
    fun tearDown() {
        TransferHub.stop()
        NfcTagCache.clear()
        clearPeers()
    }

    private suspend fun startListener(name: String = "Test Phone"): Int {
        val listen = TransferTool(app, KvStore(app), "transfer_listen", advertiserFactory = { FakeAdvertiser() })
        val out = listen.execute(
            buildJsonObject {
                put("action", "start")
                put("port", 0)
                put("name", name)
            },
        )
        val root = TransferCodec.parseJsonObject(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        return TransferHub.port
    }

    private fun tool(name: String, io: FakeNfcOfferIo): TransferNfcTool =
        TransferNfcTool(app, KvStore(app), io, name)

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

    private fun readJson(payload: String): String = buildJsonObject {
        putJsonArray("records") {
            add(buildJsonObject { put("kind", "text"); put("text", "hello") })
            add(buildJsonObject {
                put("kind", "mime")
                put("mimeType", TransferNfcCodec.MIME)
                put("payloadHex", hex(payload.toByteArray(Charsets.UTF_8)))
                put("payloadText", payload)
            })
        }
    }.toString()

    private fun outputJson(out: String): JsonObject = TransferCodec.parseJsonObject(out)

    @Test
    fun writeWithoutListenReturnsNotListening() = runBlocking {
        val io = FakeNfcOfferIo()
        val out = tool("transfer_nfc_write", io).execute(
            buildJsonObject { put("host", "192.168.50.10") },
        )
        val root = outputJson(out)
        assertEquals(false, TransferCodec.boolField(root, "ok"))
        assertEquals("not_listening", TransferCodec.stringField(root, "reason"))
        assertEquals(0, io.writes)
    }

    @Test
    fun writeWithExplicitHostWritesOfferAndHidesToken() = runBlocking {
        val port = startListener("My Phone")
        val io = FakeNfcOfferIo()
        val out = tool("transfer_nfc_write", io).execute(
            buildJsonObject { put("host", "192.168.50.10") },
        )
        val root = outputJson(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        assertEquals(true, TransferCodec.boolField(root, "written"))
        assertEquals(128L, TransferCodec.longField(root, "bytes"))
        assertEquals("A1B2C3D4", TransferCodec.stringField(root, "uid"))
        assertEquals("My Phone", TransferCodec.stringField(root, "name"))
        assertEquals("192.168.50.10", TransferCodec.stringField(root, "host"))
        assertEquals(port.toLong(), TransferCodec.longField(root, "port"))
        val code = TransferHub.code!!
        assertEquals(TransferCodec.formatPairingCode(code), TransferCodec.stringField(root, "code"))
        assertEquals(false, TransferCodec.boolField(root, "tokenIncluded"))
        assertEquals(1, io.writes)
        val parsed = TransferNfcCodec.parseOfferJson(io.writtenPayloads.single())
        assertTrue(parsed is TransferNfcCodec.ParseResult.Ok)
        val offer = (parsed as TransferNfcCodec.ParseResult.Ok).offer
        assertEquals("My Phone", offer.name)
        assertEquals("192.168.50.10", offer.host)
        assertEquals(port, offer.port)
        assertEquals(code, offer.code)
        assertEquals(null, offer.token)
        val urls = root["urls"] as JsonArray
        assertEquals(TransferHub.urls.size, urls.size)
        assertTrue(TransferCodec.stringField(root, "note")!!.contains("直传"))
    }

    @Test
    fun writeAcceptsHostWithMatchingPortAndRejectsMismatch() = runBlocking {
        val port = startListener()
        val io = FakeNfcOfferIo()
        val ok = outputJson(
            tool("transfer_nfc_write", io).execute(
                buildJsonObject { put("host", "192.168.50.10:$port") },
            ),
        )
        assertEquals(true, TransferCodec.boolField(ok, "ok"))
        assertEquals("192.168.50.10", TransferCodec.stringField(ok, "host"))

        val otherPort = if (port == 8978) 8979 else 8978
        val mismatch = outputJson(
            tool("transfer_nfc_write", io).execute(
                buildJsonObject { put("host", "192.168.50.10:$otherPort") },
            ),
        )
        assertEquals(false, TransferCodec.boolField(mismatch, "ok"))
        assertEquals("port_mismatch", TransferCodec.stringField(mismatch, "reason"))
    }

    @Test
    fun writeDefaultHostUsesLocalIpv4OrReportsNoLanAddress() = runBlocking {
        startListener()
        val io = FakeNfcOfferIo()
        val out = tool("transfer_nfc_write", io).execute(buildJsonObject {})
        val root = outputJson(out)
        val ips = TransferHub.localIpv4Addresses()
        if (ips.isEmpty()) {
            assertEquals(false, TransferCodec.boolField(root, "ok"))
            assertEquals("no_lan_address", TransferCodec.stringField(root, "reason"))
        } else {
            assertEquals(true, TransferCodec.boolField(root, "ok"))
            val host = TransferCodec.stringField(root, "host")
            assertTrue(host != null && host in ips)
            assertEquals(1, io.writes)
        }
    }

    @Test
    fun writeIncludeTokenRequiresConfirmAndNeverLeaksToken() = runBlocking {
        val port = startListener("Token Phone")
        val io = FakeNfcOfferIo()
        val noConfirm = outputJson(
            tool("transfer_nfc_write", io).execute(
                buildJsonObject {
                    put("host", "192.168.50.10")
                    put("include_token", true)
                },
            ),
        )
        assertEquals(false, TransferCodec.boolField(noConfirm, "ok"))
        assertEquals("confirm_required", TransferCodec.stringField(noConfirm, "reason"))
        assertEquals(0, io.writes)

        val out = tool("transfer_nfc_write", io).execute(
            buildJsonObject {
                put("host", "192.168.50.10")
                put("include_token", true)
                put("confirm", true)
            },
        )
        val root = outputJson(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        assertEquals(true, TransferCodec.boolField(root, "tokenIncluded"))
        val token = TransferHub.instance()!!.selfToken!!
        assertEquals(TransferCodec.maskSecret(token), TransferCodec.stringField(root, "tokenMasked"))
        assertFalse("输出不得含完整令牌", out.contains(token))
        val offer = (TransferNfcCodec.parseOfferJson(io.writtenPayloads.single()) as TransferNfcCodec.ParseResult.Ok).offer
        assertEquals(token, offer.token)
        assertEquals(port, offer.port)
    }

    @Test
    fun writeMapsAvailabilityAndIoErrors() = runBlocking {
        startListener()
        val unavailable = FakeNfcOfferIo().apply { availability = "ERROR: NFC 未开启" }
        val out1 = outputJson(
            tool("transfer_nfc_write", unavailable).execute(
                buildJsonObject { put("host", "192.168.50.10") },
            ),
        )
        assertEquals(false, TransferCodec.boolField(out1, "ok"))
        assertEquals("nfc_unavailable", TransferCodec.stringField(out1, "reason"))
        assertEquals("ERROR: NFC 未开启", TransferCodec.stringField(out1, "message"))
        assertEquals(0, unavailable.writes)

        val failing = FakeNfcOfferIo().apply {
            writeResult = NfcWriteResult.Err("tag_too_small", "需要 300 字节，标签可用 128 字节")
        }
        val out2 = outputJson(
            tool("transfer_nfc_write", failing).execute(
                buildJsonObject { put("host", "192.168.50.10") },
            ),
        )
        assertEquals(false, TransferCodec.boolField(out2, "ok"))
        assertEquals("tag_too_small", TransferCodec.stringField(out2, "reason"))
        assertEquals("需要 300 字节，标签可用 128 字节", TransferCodec.stringField(out2, "message"))
    }

    @Test
    fun writeRejectsInvalidHostAndKeepsValidHostWorking() = runBlocking {
        startListener()
        val io = FakeNfcOfferIo()
        val bad = outputJson(
            tool("transfer_nfc_write", io).execute(
                buildJsonObject { put("host", "fe80::1") },
            ),
        )
        assertEquals(false, TransferCodec.boolField(bad, "ok"))
        assertEquals("invalid_host", TransferCodec.stringField(bad, "reason"))
        assertEquals(0, io.writes)

        val ok = outputJson(
            tool("transfer_nfc_write", io).execute(
                buildJsonObject { put("host", "192.168.50.10") },
            ),
        )
        assertEquals(true, TransferCodec.boolField(ok, "ok"))
        assertEquals(1, io.writes)
    }

    @Test
    fun readMapsFailedToConnectToReadFailedWithSource() = runBlocking {
        val failedJson = """{"failedToConnect":true,"records":[]}"""
        val io = FakeNfcOfferIo()
        for (source in listOf("cache", "tap")) {
            io.readResult = NfcReadResult.Ok(failedJson, source)
            val root = outputJson(tool("transfer_nfc_read", io).execute(buildJsonObject {}))
            assertEquals(false, TransferCodec.boolField(root, "ok"))
            assertEquals("read_failed", TransferCodec.stringField(root, "reason"))
            assertEquals(source, TransferCodec.stringField(root, "source"))
            assertTrue(TransferCodec.stringField(root, "message")!!.contains("重新贴卡"))
        }
    }

    @Test
    fun hubSnapshotMatchesSessionAndResetsOnStopAndFailedStart() = runBlocking {
        startListener("Test Phone")
        val snap = TransferHub.snapshot()
        assertTrue(snap != null)
        assertEquals(TransferHub.code, snap!!.code)
        assertEquals(TransferHub.port, snap.port)
        assertEquals(TransferHub.deviceName, snap.deviceName)
        assertEquals(TransferHub.urls, snap.urls)
        assertEquals("Test Phone", snap.deviceName)

        TransferHub.stop()
        assertTrue(TransferHub.snapshot() == null)
        assertEquals("AndAgent", TransferHub.deviceName)

        startListener("Test Phone")
        val occupied = java.net.ServerSocket(0)
        try {
            val port = occupied.localPort
            val failed = runCatching {
                TransferHub.start(
                    dir = app.filesDir,
                    requestedPort = port,
                    pairingCode = "123456",
                    selfToken = "a".repeat(64),
                    deviceName = "Should Reset",
                    requireConfirm = true,
                    maxFileBytes = 1024L,
                    onHistory = {},
                )
            }
            assertTrue("占用端口应导致 start 失败", failed.isFailure)
            assertEquals("AndAgent", TransferHub.deviceName)
            assertTrue(TransferHub.snapshot() == null)
        } finally {
            occupied.close()
        }
    }

    @Test
    fun readReturnsFormattedOfferForCacheAndTapSources() = runBlocking {
        val payload = TransferNfcCodec.encodeOffer("Peer Phone", "192.168.1.9", 8978, "654321")
        val io = FakeNfcOfferIo()
        for (source in listOf("cache", "tap")) {
            io.readResult = NfcReadResult.Ok(readJson(payload), source)
            val out = tool("transfer_nfc_read", io).execute(buildJsonObject {})
            val root = outputJson(out)
            assertEquals(true, TransferCodec.boolField(root, "ok"))
            assertEquals(source, TransferCodec.stringField(root, "source"))
            val offer = root["offer"] as JsonObject
            assertEquals("Peer Phone", TransferCodec.stringField(offer, "name"))
            assertEquals("192.168.1.9", TransferCodec.stringField(offer, "host"))
            assertEquals(8978L, TransferCodec.longField(offer, "port"))
            assertEquals("http://192.168.1.9:8978", TransferCodec.stringField(offer, "url"))
            assertEquals("654 321", TransferCodec.stringField(offer, "code"))
            assertEquals(false, TransferCodec.boolField(offer, "hasToken"))
            assertFalse(offer.containsKey("tokenMasked"))
            val note = TransferCodec.stringField(root, "note")!!
            assertTrue(note.contains("未认证数据"))
            assertTrue(note.contains("offer.url"))
            assertTrue(note.contains("host:port"))
        }
    }

    @Test
    fun readNoteAndOfferUrlKeepNonDefaultPort() = runBlocking {
        val payload = TransferNfcCodec.encodeOffer("Peer", "10.0.0.2", 9000, "123456")
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val root = outputJson(tool("transfer_nfc_read", io).execute(buildJsonObject {}))
        val offer = root["offer"] as JsonObject
        val url = TransferCodec.stringField(offer, "url")!!
        assertTrue(url.contains(":9000"))
        val note = TransferCodec.stringField(root, "note")!!
        assertTrue(note.contains("offer.url"))
        assertTrue(note.contains("host:port"))
        assertTrue(note.contains("8978"))
    }

    @Test
    fun readWithTokenMasksTokenAndNeverLeaksIt() = runBlocking {
        val token = "c".repeat(64)
        val payload = TransferNfcCodec.encodeOffer("Peer", "10.0.0.2", 9000, "123456", token)
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val out = tool("transfer_nfc_read", io).execute(buildJsonObject {})
        val root = outputJson(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        val offer = root["offer"] as JsonObject
        assertEquals(true, TransferCodec.boolField(offer, "hasToken"))
        assertEquals(TransferCodec.maskSecret(token), TransferCodec.stringField(offer, "tokenMasked"))
        assertFalse("输出不得含完整令牌", out.contains(token))
    }

    @Test
    fun readMapsNoOfferAndUnavailable() = runBlocking {
        val noOffer = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok("""{"records":[]}""", "tap")
        }
        val out1 = outputJson(tool("transfer_nfc_read", noOffer).execute(buildJsonObject {}))
        assertEquals(false, TransferCodec.boolField(out1, "ok"))
        assertEquals("no_offer", TransferCodec.stringField(out1, "reason"))
        assertEquals("该标签不含 andagent 互传配对数据", TransferCodec.stringField(out1, "message"))
        assertEquals("tap", TransferCodec.stringField(out1, "source"))

        val unavailable = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Err("nfc_unavailable", "ERROR: NFC 未开启，请在系统设置中开启")
        }
        val out2 = outputJson(tool("transfer_nfc_read", unavailable).execute(buildJsonObject {}))
        assertEquals(false, TransferCodec.boolField(out2, "ok"))
        assertEquals("nfc_unavailable", TransferCodec.stringField(out2, "reason"))
    }

    @Test
    fun readRegisterRequiresToken() = runBlocking {
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321")
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val out = outputJson(
            tool("transfer_nfc_read", io).execute(buildJsonObject { put("register", true) }),
        )
        assertEquals(false, TransferCodec.boolField(out, "ok"))
        assertEquals("no_token", TransferCodec.stringField(out, "reason"))
    }

    @Test
    fun readRegisterWritesPeerReusesRejectsAndOverwrites() = runBlocking {
        val token = "d".repeat(64)
        val nick = "peer-nfc"
        val payload = TransferNfcCodec.encodeOffer("Peer Phone", "192.168.1.9", 8978, "654321", token)
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val store = KvTransferStore(KvStore(app), TransferCodec.NS_TRUST)

        val out1 = tool("transfer_nfc_read", io).execute(
            buildJsonObject {
                put("register", true)
                put("nickname", nick)
            },
        )
        val root1 = outputJson(out1)
        assertEquals(true, TransferCodec.boolField(root1, "ok"))
        assertEquals(true, TransferCodec.boolField(root1, "registered"))
        assertEquals(false, TransferCodec.boolField(root1, "reused"))
        assertEquals(nick, TransferCodec.stringField(root1, "nickname"))
        assertEquals("192.168.1.9:8978", TransferCodec.stringField(root1, "host"))
        assertFalse("输出不得含完整令牌", out1.contains(token))
        val peer = TransferCodec.decodePeer(store.readJson(TransferCodec.peerKey(nick)))!!
        assertEquals(nick, peer.nickname)
        assertEquals("192.168.1.9:8978", peer.host)
        assertEquals(token, peer.token)

        val out2 = tool("transfer_nfc_read", io).execute(
            buildJsonObject {
                put("register", true)
                put("nickname", nick)
            },
        )
        val root2 = outputJson(out2)
        assertEquals(true, TransferCodec.boolField(root2, "ok"))
        assertEquals(true, TransferCodec.boolField(root2, "registered"))
        assertEquals(true, TransferCodec.boolField(root2, "reused"))

        val payloadDiffHost = TransferNfcCodec.encodeOffer("Peer Phone", "192.168.1.10", 8978, "654321", token)
        io.readResult = NfcReadResult.Ok(readJson(payloadDiffHost), "tap")
        val out3 = outputJson(
            tool("transfer_nfc_read", io).execute(
                buildJsonObject {
                    put("register", true)
                    put("nickname", nick)
                },
            ),
        )
        assertEquals(false, TransferCodec.boolField(out3, "ok"))
        assertEquals("peer_exists", TransferCodec.stringField(out3, "reason"))

        val out4 = outputJson(
            tool("transfer_nfc_read", io).execute(
                buildJsonObject {
                    put("register", true)
                    put("nickname", nick)
                    put("overwrite", true)
                },
            ),
        )
        assertEquals(true, TransferCodec.boolField(out4, "ok"))
        assertEquals(true, TransferCodec.boolField(out4, "registered"))
        assertEquals(false, TransferCodec.boolField(out4, "reused"))
        val updated = TransferCodec.decodePeer(store.readJson(TransferCodec.peerKey(nick)))!!
        assertEquals("192.168.1.10:8978", updated.host)
        assertEquals(token, updated.token)
    }

    @Test
    fun readRegisterDerivesNicknameAndValidatesExplicitNickname() = runBlocking {
        val token = "e".repeat(64)
        val payload = TransferNfcCodec.encodeOffer("张三", "192.168.1.9", 8978, "654321", token)
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val out = outputJson(
            tool("transfer_nfc_read", io).execute(buildJsonObject { put("register", true) }),
        )
        assertEquals(true, TransferCodec.boolField(out, "ok"))
        assertEquals("peer", TransferCodec.stringField(out, "nickname"))
        val store = KvTransferStore(KvStore(app), TransferCodec.NS_TRUST)
        assertTrue(store.readJson(TransferCodec.peerKey("peer")) != null)

        val bad = outputJson(
            tool("transfer_nfc_read", io).execute(
                buildJsonObject {
                    put("register", true)
                    put("nickname", "bad nick")
                },
            ),
        )
        assertEquals(false, TransferCodec.boolField(bad, "ok"))
        assertEquals("bad_request", TransferCodec.stringField(bad, "reason"))
    }

    @Test
    fun readTokenOnlyOfferOmitsCodeField() = runBlocking {
        val token = "a".repeat(64)
        val payload = """{"v":1,"proto":"andagent-transfer/1","name":"Peer","host":"10.0.0.2","port":8978,"token":"$token"}"""
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val out = tool("transfer_nfc_read", io).execute(buildJsonObject {})
        val root = outputJson(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        val offer = root["offer"] as JsonObject
        assertEquals(true, TransferCodec.boolField(offer, "hasToken"))
        assertFalse(offer.containsKey("code"))
        assertFalse("输出不得含完整令牌", out.contains(token))
    }

    @Test
    fun writeFailsWithoutWriteWhenSessionStoppedWhileAwaitingTag() = runBlocking {
        startListener()
        val io = FakeNfcOfferIo().apply { gate = CompletableDeferred() }
        var out: String? = null
        val job = launch(Dispatchers.Default) {
            out = tool("transfer_nfc_write", io).execute(
                buildJsonObject { put("host", "192.168.50.10") },
            )
        }
        io.entered.await()
        TransferHub.stop()
        io.gate!!.complete(Unit)
        job.join()
        val root = outputJson(out!!)
        assertEquals(false, TransferCodec.boolField(root, "ok"))
        assertEquals("session_changed", TransferCodec.stringField(root, "reason"))
        assertEquals(0, io.writes)
    }

    @Test
    fun writeFailsWithoutWriteWhenSessionRestartedWhileAwaitingTag() = runBlocking {
        startListener()
        val io = FakeNfcOfferIo().apply { gate = CompletableDeferred() }
        var out: String? = null
        val job = launch(Dispatchers.Default) {
            out = tool("transfer_nfc_write", io).execute(
                buildJsonObject { put("host", "192.168.50.10") },
            )
        }
        io.entered.await()
        TransferHub.stop()
        startListener("New Phone")
        io.gate!!.complete(Unit)
        job.join()
        val root = outputJson(out!!)
        assertEquals(false, TransferCodec.boolField(root, "ok"))
        assertEquals("session_changed", TransferCodec.stringField(root, "reason"))
        assertEquals(0, io.writes)
        assertTrue(TransferHub.snapshot() != null)
    }

    @Test
    fun readRedactsNameWhenItEqualsToken() = runBlocking {
        val token = "a".repeat(64)
        val payload = TransferNfcCodec.encodeOffer(token, "10.0.0.2", 9000, "123456", token)
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val out = tool("transfer_nfc_read", io).execute(buildJsonObject {})
        val root = outputJson(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        assertFalse("整个输出不得含完整令牌", out.contains(token))
        val offer = root["offer"] as JsonObject
        assertEquals(TransferCodec.maskSecret(token), TransferCodec.stringField(offer, "name"))
        assertEquals(TransferCodec.maskSecret(token), TransferCodec.stringField(offer, "tokenMasked"))
    }

    @Test
    fun readRedactsUppercaseTokenInName() = runBlocking {
        val token = "a".repeat(64)
        val payload = TransferNfcCodec.encodeOffer(token.uppercase(), "10.0.0.2", 9000, "123456", token)
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "tap")
        }
        val out = tool("transfer_nfc_read", io).execute(buildJsonObject {})
        val root = outputJson(out)
        assertEquals(true, TransferCodec.boolField(root, "ok"))
        assertFalse("整个输出不得含完整令牌（小写）", out.contains(token))
        assertFalse("整个输出不得含完整令牌（大写）", out.contains(token.uppercase()))
        val offer = root["offer"] as JsonObject
        assertEquals(TransferCodec.maskSecret(token), TransferCodec.stringField(offer, "name"))
    }

    @Test
    fun readWithoutRegisterDoesNotWritePeer() = runBlocking {
        val token = "f".repeat(64)
        val payload = TransferNfcCodec.encodeOffer("Peer", "192.168.1.9", 8978, "654321", token)
        val io = FakeNfcOfferIo().apply {
            readResult = NfcReadResult.Ok(readJson(payload), "cache")
        }
        val out = outputJson(tool("transfer_nfc_read", io).execute(buildJsonObject {}))
        assertEquals(true, TransferCodec.boolField(out, "ok"))
        assertFalse(out.containsKey("registered"))
        val store = KvTransferStore(KvStore(app), TransferCodec.NS_TRUST)
        assertTrue(store.keys(TransferCodec.PEER_KEY_PREFIX).isEmpty())
    }
}
