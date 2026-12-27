package com.dc.andagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R156：TrackerDetectRules / TrackerScanSession 纯 JVM 单元测试。
 * 测试向量均按公开广播格式手工构造（Apple Find My 0x004C 0x12 0x19、
 * Samsung SmartTag FD5A / Find My Mobile FD69、Tile FEED、Chipolo FE33、
 * PebbleBee FA25），不依赖真机或任何外部实现。
 */
class TrackerDetectRulesTest {

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    /** 构造合法 Apple Find My 广播载荷（不含 2 字节公司 ID）；payload[3..10] 为 01..08。 */
    private fun apple(status: Int, size: Int = 27): ByteArray {
        val p = ByteArray(size)
        if (size > 0) p[0] = 0x12
        if (size > 1) p[1] = 0x19
        if (size > 2) p[2] = status.toByte()
        for (i in 3 until minOf(size, 11)) p[i] = (i - 2).toByte()
        return p
    }

    private fun smartTag(size: Int = 12, first: Int = 0x10): ByteArray {
        val d = ByteArray(size)
        if (size > 0) d[0] = first.toByte()
        for (i in 4 until minOf(size, 12)) d[i] = (i - 3).toByte() // 4->1 .. 11->8
        return d
    }

    private fun findMyMobile(size: Int = 13): ByteArray {
        val d = ByteArray(size)
        for (i in 1 until minOf(size, 13)) d[i] = i.toByte() // 1..12
        return d
    }

    private fun classify(
        manufacturers: List<Pair<Int, ByteArray>> = emptyList(),
        serviceData: Map<String, ByteArray> = emptyMap(),
        serviceUuids: List<String> = emptyList(),
    ): TrackerHit? = TrackerDetectRules.classify(manufacturers, serviceData, serviceUuids)

    private fun report(session: TrackerScanSession, scannedMs: Int, devicesSeen: Int) =
        Json.parseToJsonElement(session.reportJson(scannedMs, devicesSeen)).jsonObject

    // ---------- Apple ----------

    @Test
    fun appleAirTagPayloadDecoded() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x10)))
        assertNotNull(hit)
        assertEquals("airtag", hit!!.kind)
        assertEquals("AirTag", hit.label)
        assertEquals("Apple", hit.vendor)
        assertEquals("full", hit.battery)
        assertEquals(0x10, hit.statusByte)
        assertEquals("0102030405060708", hit.identity)
        assertEquals("payload", hit.identitySource)
    }

    @Test
    fun appleFindMyAccessoryTypeBits() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x20)))!!
        assertEquals("apple_findmy", hit.kind)
        assertEquals("Apple Find My 网络配件（第三方）", hit.label)
        assertEquals("Apple", hit.vendor)
        assertEquals("full", hit.battery)
        assertEquals(0x20, hit.statusByte)
    }

    @Test
    fun appleFindMyUnknownWhenTypeBitsZero() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x00)))!!
        assertEquals("apple_findmy_unknown", hit.kind)
        assertEquals("Apple Find My 设备（类型未知）", hit.label)
        assertEquals("Apple", hit.vendor)
        assertEquals("full", hit.battery)
    }

    @Test
    fun appleBatteryMedium() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x40)))!!
        assertEquals("medium", hit.battery)
        assertEquals("apple_findmy_unknown", hit.kind)
        assertEquals(0x40, hit.statusByte)
    }

    @Test
    fun appleBatteryLow() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x80)))!!
        assertEquals("low", hit.battery)
        assertEquals("apple_findmy_unknown", hit.kind)
        assertEquals(0x80, hit.statusByte)
    }

    @Test
    fun appleBatteryVeryLow() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0xC0)))!!
        assertEquals("very_low", hit.battery)
        assertEquals("apple_findmy_unknown", hit.kind)
        assertEquals(0xC0, hit.statusByte)
    }

    @Test
    fun appleRejectsWrongFirstPrefixByte() {
        assertNull(classify(manufacturers = listOf(0x004C to bytes(0x11, 0x19, 0x10, 1, 2, 3, 4, 5, 6, 7, 8))))
    }

    @Test
    fun appleRejectsWrongSecondPrefixByte() {
        assertNull(classify(manufacturers = listOf(0x004C to bytes(0x12, 0x18, 0x10, 1, 2, 3, 4, 5, 6, 7, 8))))
    }

    @Test
    fun appleRejectsTooShortPayload() {
        assertNull(classify(manufacturers = listOf(0x004C to bytes(0x12, 0x19))))
        assertNull(classify(manufacturers = listOf(0x004C to ByteArray(0))))
    }

    @Test
    fun appleShortValidPayloadFallsBackToMac() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x10, size = 5)))!!
        assertEquals("airtag", hit.kind)
        assertEquals("full", hit.battery)
        assertNull(hit.identity)
        assertEquals("mac", hit.identitySource)
    }

    @Test
    fun appleRejectsOtherCompanyId() {
        assertNull(classify(manufacturers = listOf(0x004D to apple(0x10))))
    }

    // ---------- Samsung ----------

    @Test
    fun samsungSmartTagPayloadIdentity() {
        val hit = classify(serviceData = mapOf("fd5a" to smartTag()))!!
        assertEquals("samsung_smarttag", hit.kind)
        assertEquals("Samsung SmartTag", hit.label)
        assertEquals("Samsung", hit.vendor)
        assertEquals("0102030405060708", hit.identity)
        assertEquals("payload", hit.identitySource)
    }

    @Test
    fun samsungSmartTagAcceptsMaskedFirstByte() {
        val hit = classify(serviceData = mapOf("fd5a" to smartTag(first = 0x11)))!!
        assertEquals("samsung_smarttag", hit.kind)
        assertEquals("0102030405060708", hit.identity)
    }

    @Test
    fun samsungSmartTagRejectsOtherFirstBytes() {
        assertNull(classify(serviceData = mapOf("fd5a" to smartTag(first = 0x18))))
        assertNull(classify(serviceData = mapOf("fd5a" to smartTag(first = 0x00))))
        // Kotlin Byte 有符号：0x90 存为 -112，按 & 0xF8 应为 0x90 != 0x10，不得误判为 SmartTag
        assertNull(classify(serviceData = mapOf("fd5a" to smartTag(first = 0x90))))
        assertNull(classify(serviceData = mapOf("fd5a" to smartTag(first = 0xF0))))
    }

    @Test
    fun samsungSmartTagShortPayloadFallsBackToMac() {
        val hit = classify(serviceData = mapOf("fd5a" to smartTag(size = 5)))!!
        assertEquals("samsung_smarttag", hit.kind)
        assertNull(hit.identity)
        assertEquals("mac", hit.identitySource)
    }

    @Test
    fun samsungFindMyMobilePayloadIdentity() {
        val hit = classify(serviceData = mapOf("fd69" to findMyMobile()))!!
        assertEquals("samsung_find_my_mobile", hit.kind)
        assertEquals("Samsung Find My Mobile / SmartThings Find 设备", hit.label)
        assertEquals("Samsung", hit.vendor)
        assertEquals("0102030405060708090a0b0c", hit.identity)
        assertEquals("payload", hit.identitySource)
    }

    @Test
    fun samsungFindMyMobileUuidOnlyStillHits() {
        val hit = classify(serviceUuids = listOf("fd69"))!!
        assertEquals("samsung_find_my_mobile", hit.kind)
        assertNull(hit.identity)
        assertEquals("mac", hit.identitySource)
    }

    @Test
    fun samsungFindMyMobileShortPayloadFallsBackToMac() {
        val hit = classify(serviceData = mapOf("fd69" to bytes(1, 2, 3)))!!
        assertEquals("samsung_find_my_mobile", hit.kind)
        assertNull(hit.identity)
        assertEquals("mac", hit.identitySource)
    }

    // ---------- Tile ----------

    @Test
    fun tileFeedValidSignature() {
        val hit = classify(serviceData = mapOf("feed" to bytes(0x02, 0x00, 0xaa, 0xbb)))!!
        assertEquals("tile", hit.kind)
        assertEquals("Tile 追踪器", hit.label)
        assertEquals("Tile", hit.vendor)
        assertNull(hit.identity)
        assertEquals("mac", hit.identitySource)
    }

    @Test
    fun tileFeedRejectsWrongSignatureOrShortData() {
        assertNull(classify(serviceData = mapOf("feed" to bytes(0x02, 0x01, 0xaa))))
        assertNull(classify(serviceData = mapOf("feed" to bytes(0x02))))
    }

    // ---------- Chipolo / PebbleBee ----------

    @Test
    fun chipoloUuidOrServiceDataHits() {
        val byUuid = classify(serviceUuids = listOf("fe33"))!!
        assertEquals("chipolo", byUuid.kind)
        assertEquals("Chipolo 追踪器", byUuid.label)
        assertEquals("Chipolo", byUuid.vendor)
        assertNull(byUuid.identity)
        assertEquals("mac", byUuid.identitySource)

        val byData = classify(serviceData = mapOf("fe33" to bytes(1, 2, 3)))!!
        assertEquals("chipolo", byData.kind)
        assertNull(byData.identity)
    }

    @Test
    fun pebbleBeeUuidOrServiceDataHits() {
        val byUuid = classify(serviceUuids = listOf("fa25"))!!
        assertEquals("pebblebee", byUuid.kind)
        assertEquals("PebbleBee 追踪器", byUuid.label)
        assertEquals("PebbleBee", byUuid.vendor)
        assertNull(byUuid.identity)
        assertEquals("mac", byUuid.identitySource)

        val byData = classify(serviceData = mapOf("fa25" to bytes(1, 2, 3)))!!
        assertEquals("pebblebee", byData.kind)
    }

    // ---------- UUID 归一化 ----------

    @Test
    fun uuidFullAndShortFormsBothMatch() {
        val full = "0000fd5a-0000-1000-8000-00805f9b34fb"
        assertEquals("fd5a", TrackerDetectRules.uuid16(full))
        assertEquals("fd5a", TrackerDetectRules.uuid16("FD5A"))
        assertEquals("fd5a", TrackerDetectRules.uuid16(" 0000FD5A-0000-1000-8000-00805F9B34FB "))

        val byFull = classify(serviceData = mapOf(full to smartTag()))!!
        assertEquals("samsung_smarttag", byFull.kind)
        val byShort = classify(serviceData = mapOf("FD5A" to smartTag()))!!
        assertEquals("samsung_smarttag", byShort.kind)
        val chipoloFull = classify(serviceUuids = listOf("0000fe33-0000-1000-8000-00805f9b34fb"))!!
        assertEquals("chipolo", chipoloFull.kind)
    }

    @Test
    fun uuidGarbageDoesNotThrowAndDoesNotMatch() {
        assertNull(TrackerDetectRules.uuid16(""))
        assertNull(TrackerDetectRules.uuid16("fd5a-xxxx"))
        assertNull(TrackerDetectRules.uuid16("12345"))
        assertNull(TrackerDetectRules.uuid16("0000fd5a-0000-1000-8000-00805f9b34fc"))
        assertNull(
            classify(
                serviceData = mapOf("" to smartTag(), "fd5a-xxxx" to smartTag()),
                serviceUuids = listOf("", "fd5a-xxxx", "zzzz"),
            )
        )
    }

    // ---------- 优先级 / 未知 / 健壮性 ----------

    @Test
    fun appleWinsOverSamsungWhenBothPresent() {
        val hit = classify(
            manufacturers = listOf(0x004C to apple(0x10)),
            serviceData = mapOf("fd5a" to smartTag()),
            serviceUuids = listOf("fe33"),
        )!!
        assertEquals("airtag", hit.kind)
    }

    @Test
    fun invalidAppleFallsThroughToSamsung() {
        val hit = classify(
            manufacturers = listOf(0x004C to bytes(0x11, 0x19, 0x10)),
            serviceData = mapOf("fd5a" to smartTag()),
        )!!
        assertEquals("samsung_smarttag", hit.kind)
    }

    @Test
    fun unknownServiceDataReturnsNull() {
        assertNull(classify(serviceData = mapOf("1234" to bytes(1, 2, 3)), serviceUuids = listOf("abcd")))
    }

    @Test
    fun emptyInputsAndEmptyArraysReturnNullWithoutThrowing() {
        assertNull(classify())
        assertNull(
            classify(
                manufacturers = listOf(0x004C to ByteArray(0)),
                serviceData = mapOf("fd5a" to ByteArray(0), "feed" to ByteArray(0)),
                serviceUuids = emptyList(),
            )
        )
    }

    // ---------- TrackerScanSession ----------

    private fun airTagHit(identity: String? = "0102030405060708") = TrackerHit(
        kind = "airtag",
        label = "AirTag",
        vendor = "Apple",
        identity = identity,
        identitySource = if (identity != null) "payload" else "mac",
        battery = "full",
        statusByte = 0x10,
    )

    @Test
    fun sessionMergesSameIdentityAcrossMacs() {
        val session = TrackerScanSession()
        session.add(airTagHit(), -70, 1000L, "AA:BB:CC:DD:EE:01", "tag-a")
        session.add(airTagHit(), -55, 2000L, "AA:BB:CC:DD:EE:02", "tag-b")

        assertEquals(2, session.trackerMacCount())
        val root = report(session, 8000, 2)
        assertEquals(1, root["trackerCount"]!!.jsonPrimitive.int)
        val t = root["trackers"]!!.jsonArray[0].jsonObject
        assertEquals(2, t["sightings"]!!.jsonPrimitive.int)
        assertEquals(-55, t["bestRssi"]!!.jsonPrimitive.int)
        assertEquals(-70, t["minRssi"]!!.jsonPrimitive.int)
        assertEquals(-55, t["lastRssi"]!!.jsonPrimitive.int)
        assertEquals("AA:BB:CC:DD:EE:02", t["mac"]!!.jsonPrimitive.content)
        assertEquals("tag-b", t["name"]!!.jsonPrimitive.content)
        // 时间字段保留调用方传入的扫描相对毫秒（不再二次归零）
        assertEquals(1000L, t["firstSeenMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(2000L, t["lastSeenMs"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun sessionKeepsScanRelativeTimeOffsetsFromScanStart() {
        val session = TrackerScanSession()
        session.add(airTagHit(), -65, 7000L, "AA:BB:CC:DD:EE:01", null)
        session.add(airTagHit(), -60, 7500L, "AA:BB:CC:DD:EE:01", null)
        val t = report(session, 8000, 1)["trackers"]!!.jsonArray[0].jsonObject
        assertEquals(7000L, t["firstSeenMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(7500L, t["lastSeenMs"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun sessionKeepsDifferentIdentitiesSeparate() {
        val session = TrackerScanSession()
        session.add(airTagHit("0102030405060708"), -60, 100L, "AA:BB:CC:DD:EE:01", null)
        session.add(airTagHit("1112131415161718"), -50, 200L, "AA:BB:CC:DD:EE:01", null)
        val root = report(session, 8000, 1)
        assertEquals(2, root["trackerCount"]!!.jsonPrimitive.int)
        assertEquals(1, session.trackerMacCount())
    }

    @Test
    fun sessionJsonSortsByBestRssiAndReportsUnknownDevices() {
        val session = TrackerScanSession()
        session.add(
            TrackerHit("tile", "Tile 追踪器", "Tile", null, "mac"),
            -60, 100L, "AA:BB:CC:DD:EE:03", "tile-1",
        )
        session.add(airTagHit(), -50, 100L, "AA:BB:CC:DD:EE:01", "air-1")
        session.add(
            TrackerHit("samsung_smarttag", "Samsung SmartTag", "Samsung", "0102030405060708", "payload"),
            -70, 100L, "AA:BB:CC:DD:EE:02", "tag-2",
        )
        val root = report(session, 8000, 5)
        assertEquals(3, root["trackerCount"]!!.jsonPrimitive.int)
        assertEquals(5, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(2, root["unknownDevices"]!!.jsonPrimitive.int)
        assertEquals(3, session.trackerMacCount())

        val trackers = root["trackers"]!!.jsonArray
        assertEquals("airtag", trackers[0].jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("tile", trackers[1].jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("samsung_smarttag", trackers[2].jsonObject["kind"]!!.jsonPrimitive.content)

        // 有 tracker 时不输出 guide
        assertNull(root["guide"])

        val limits = root["limits"]!!.jsonArray
        assertEquals(5, limits.size)
        assertTrue(limits.any { it.jsonPrimitive.content.contains("不能判断是否正在被跟踪") })
    }

    @Test
    fun sessionUnknownDevicesClampedAtZero() {
        val session = TrackerScanSession()
        session.add(airTagHit(), -60, 100L, "AA:BB:CC:DD:EE:01", null)
        session.add(airTagHit("1112131415161718"), -60, 100L, "AA:BB:CC:DD:EE:02", null)
        val root = report(session, 8000, 1)
        assertEquals(0, root["unknownDevices"]!!.jsonPrimitive.int)
    }

    @Test
    fun emptySessionReportsGuideAndAllDevicesUnknown() {
        val session = TrackerScanSession()
        val root = report(session, 5000, 3)
        assertEquals(0, root["trackerCount"]!!.jsonPrimitive.int)
        assertEquals(0, root["trackers"]!!.jsonArray.size)
        assertEquals(3, root["unknownDevices"]!!.jsonPrimitive.int)
        assertNotNull(root["guide"])
        assertTrue(root["guide"]!!.jsonPrimitive.content.contains("未发现已知追踪网络设备"))
        assertEquals(5, root["limits"]!!.jsonArray.size)
    }

    @Test
    fun sessionNullIdentityDoesNotMergeAcrossMacs() {
        val tileHit = TrackerHit("tile", "Tile 追踪器", "Tile", null, "mac")
        val session = TrackerScanSession()
        session.add(tileHit, -65, 100L, "AA:BB:CC:DD:EE:01", null)
        session.add(tileHit, -60, 200L, "AA:BB:CC:DD:EE:02", null)
        assertEquals(2, session.trackerMacCount())
        val root = report(session, 8000, 2)
        assertEquals(2, root["trackerCount"]!!.jsonPrimitive.int)
        val trackers = root["trackers"]!!.jsonArray
        for (item in trackers) {
            assertTrue(item.jsonObject["identity"] is JsonNull)
            assertEquals(1, item.jsonObject["sightings"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun sessionNullIdentityMergesSameMac() {
        val tileHit = TrackerHit("tile", "Tile 追踪器", "Tile", null, "mac")
        val session = TrackerScanSession()
        session.add(tileHit, -65, 100L, "aa:bb:cc:dd:ee:01", null)
        session.add(tileHit, -60, 200L, "AA:BB:CC:DD:EE:01", null)
        assertEquals(1, session.trackerMacCount())
        val root = report(session, 8000, 1)
        assertEquals(1, root["trackerCount"]!!.jsonPrimitive.int)
        assertEquals(2, root["trackers"]!!.jsonArray[0].jsonObject["sightings"]!!.jsonPrimitive.int)
    }

    @Test
    fun sessionJsonContainsAllTrackerFields() {
        val session = TrackerScanSession()
        session.add(airTagHit(), -50, 100L, "AA:BB:CC:DD:EE:01", "my-tag")
        val t = report(session, 8000, 1)["trackers"]!!.jsonArray[0].jsonObject
        for (key in listOf(
            "kind", "label", "vendor", "identity", "identitySource", "sightings",
            "bestRssi", "lastRssi", "minRssi", "firstSeenMs", "lastSeenMs",
            "mac", "name", "battery", "statusByte",
        )) {
            assertTrue("missing $key", t.containsKey(key))
        }
        assertEquals("full", t["battery"]!!.jsonPrimitive.content)
        assertEquals(0x10, t["statusByte"]!!.jsonPrimitive.int)
    }

    // ---------- review 补测：边界 / 优先级 / 快照一致性 ----------

    @Test
    fun appleTypeBitsThreeIsUnknownKind() {
        val hit = classify(manufacturers = listOf(0x004C to apple(0x30)))!!
        assertEquals("apple_findmy_unknown", hit.kind)
        assertEquals("full", hit.battery)
        assertEquals(0x30, hit.statusByte)
        assertEquals("0102030405060708", hit.identity)
    }

    @Test
    fun appleIdentityLengthBoundaryTenVsEleven() {
        val ten = classify(manufacturers = listOf(0x004C to apple(0x10, size = 10)))!!
        assertEquals("airtag", ten.kind)
        assertNull(ten.identity)
        assertEquals("mac", ten.identitySource)

        val eleven = classify(manufacturers = listOf(0x004C to apple(0x10, size = 11)))!!
        assertEquals("airtag", eleven.kind)
        assertEquals("0102030405060708", eleven.identity)
        assertEquals("payload", eleven.identitySource)
    }

    @Test
    fun smartTagIdentityLengthBoundaryElevenVsTwelve() {
        val eleven = classify(serviceData = mapOf("fd5a" to smartTag(size = 11)))!!
        assertEquals("samsung_smarttag", eleven.kind)
        assertNull(eleven.identity)
        assertEquals("mac", eleven.identitySource)

        val twelve = classify(serviceData = mapOf("fd5a" to smartTag(size = 12)))!!
        assertEquals("samsung_smarttag", twelve.kind)
        assertEquals("0102030405060708", twelve.identity)
    }

    @Test
    fun findMyMobileIdentityLengthBoundaryTwelveVsThirteen() {
        val twelve = classify(serviceData = mapOf("fd69" to findMyMobile(size = 12)))!!
        assertEquals("samsung_find_my_mobile", twelve.kind)
        assertNull(twelve.identity)
        assertEquals("mac", twelve.identitySource)

        val thirteen = classify(serviceData = mapOf("fd69" to findMyMobile(size = 13)))!!
        assertEquals("samsung_find_my_mobile", thirteen.kind)
        assertEquals("0102030405060708090a0b0c", thirteen.identity)
    }

    @Test
    fun googleFindMyDeviceFeaaIsExcluded() {
        // 0xFEAA 与 Eddystone 共用 UUID，明确不纳入识别
        assertNull(classify(serviceData = mapOf("feaa" to bytes(0x40, 0x00, 0x01))))
        assertNull(classify(serviceUuids = listOf("0000feaa-0000-1000-8000-00805f9b34fb")))
        // 同一条广播既有 FEAA 又有已知签名时，仍按已知签名归类
        val hit = classify(
            serviceData = mapOf("feaa" to bytes(0x40, 0x00), "fd5a" to smartTag()),
        )!!
        assertEquals("samsung_smarttag", hit.kind)
    }

    @Test
    fun priorityChainBetweenSamsungTileChipoloAndPebbleBee() {
        // FD5A 不满足首字节条件 → 落到 FD69
        val fd69Wins = classify(
            serviceData = mapOf("fd5a" to smartTag(first = 0x18), "fd69" to findMyMobile(), "feed" to bytes(0x02, 0x00)),
        )!!
        assertEquals("samsung_find_my_mobile", fd69Wins.kind)

        // FEED 签名不合法 → 落到 FE33
        val chipoloWins = classify(
            serviceData = mapOf("feed" to bytes(0x02, 0x01), "fe33" to bytes(1), "fa25" to bytes(1)),
        )!!
        assertEquals("chipolo", chipoloWins.kind)

        // FEED 合法优先于 FE33
        val tileWins = classify(
            serviceData = mapOf("feed" to bytes(0x02, 0x00), "fe33" to bytes(1)),
        )!!
        assertEquals("tile", tileWins.kind)

        // 只剩 PebbleBee
        val pebbleWins = classify(serviceData = mapOf("fa25" to bytes(1)))!!
        assertEquals("pebblebee", pebbleWins.kind)
    }

    @Test
    fun sortSameRssiUsesSightingsThenKindThenIdentity() {
        val session = TrackerScanSession()
        // 同为 -60：tile 命中 1 次，airtag 命中 2 次 → airtag 在前
        session.add(TrackerHit("tile", "Tile 追踪器", "Tile", null, "mac"), -60, 10L, "AA:00:00:00:00:01", null)
        session.add(airTagHit("aaaaaaaaaaaaaaaa"), -60, 10L, "AA:00:00:00:00:02", null)
        session.add(airTagHit("aaaaaaaaaaaaaaaa"), -60, 20L, "AA:00:00:00:00:02", null)
        val root = report(session, 8000, 2)
        val trackers = root["trackers"]!!.jsonArray
        assertEquals("airtag", trackers[0].jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("tile", trackers[1].jsonObject["kind"]!!.jsonPrimitive.content)

        // 同 rssi 同 sightings 同 kind：按 identity 升序
        val tie = TrackerScanSession()
        tie.add(airTagHit("ffffffffffffffff"), -60, 10L, "AA:00:00:00:00:03", null)
        tie.add(airTagHit("1111111111111111"), -60, 10L, "AA:00:00:00:00:04", null)
        val tieTrackers = report(tie, 8000, 2)["trackers"]!!.jsonArray
        assertEquals("1111111111111111", tieTrackers[0].jsonObject["identity"]!!.jsonPrimitive.content)
        assertEquals("ffffffffffffffff", tieTrackers[1].jsonObject["identity"]!!.jsonPrimitive.content)
    }

    @Test
    fun acceptNullHitCountsAsSeenDeviceAndUnknown() {
        val session = TrackerScanSession()
        session.accept("AA:BB:CC:DD:EE:09", null, -80, 120L, "mystery")
        session.accept("AA:BB:CC:DD:EE:09", null, -75, 220L, "mystery")
        session.accept("AA:BB:CC:DD:EE:01", airTagHit(), -55, 320L, "tag")
        val root = parse(session.finish(8000))
        assertEquals(2, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, root["trackerCount"]!!.jsonPrimitive.int)
        assertEquals(1, root["unknownDevices"]!!.jsonPrimitive.int)
        assertEquals(1, session.trackerMacCount())
    }

    @Test
    fun finishClosesSessionIgnoringLateCallbacks() {
        val session = TrackerScanSession()
        session.accept("AA:BB:CC:DD:EE:01", airTagHit(), -55, 100L, "tag")
        val first = parse(session.finish(8000))
        assertEquals(1, first["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, first["trackerCount"]!!.jsonPrimitive.int)

        // 快照生成后迟到的回调不再改变结果
        session.accept("AA:BB:CC:DD:EE:02", null, -70, 200L, "late")
        session.add(airTagHit("1111111111111111"), -50, 300L, "AA:BB:CC:DD:EE:03", "late-tag")
        session.noteHandlerError()
        val second = parse(session.finish(8000))
        assertEquals(1, second["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, second["trackerCount"]!!.jsonPrimitive.int)
        assertEquals(0, second["unknownDevices"]!!.jsonPrimitive.int)
        assertNull(second["handlerErrors"])
    }

    @Test
    fun handlerErrorsReportedOnlyWhenPresent() {
        val clean = TrackerScanSession()
        clean.accept("AA:BB:CC:DD:EE:01", airTagHit(), -55, 100L, null)
        assertNull(parse(clean.finish(8000))["handlerErrors"])

        val dirty = TrackerScanSession()
        dirty.noteHandlerError()
        dirty.noteHandlerError()
        dirty.accept("AA:BB:CC:DD:EE:01", null, -70, 100L, null)
        val root = parse(dirty.finish(8000))
        assertEquals(2, root["handlerErrors"]!!.jsonPrimitive.int)
        assertEquals(1, root["devicesSeen"]!!.jsonPrimitive.int)
        assertEquals(1, root["unknownDevices"]!!.jsonPrimitive.int)
    }

    @Test
    fun concurrentAcceptsAndSnapshotAreConsistent() {
        val session = TrackerScanSession()
        val threads = 6
        val perThread = 150
        val expectedSeen = threads * perThread
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads + 1)
        val latch = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(threads)
        val readerDone = java.util.concurrent.CountDownLatch(1)
        val snapshotViolations = java.util.concurrent.atomic.AtomicInteger(0)
        val readerError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val accepting = java.util.concurrent.atomic.AtomicBoolean(true)

        try {
            // 读线程：并发生成快照。devicesSeen 固定为本次扫描最终会出现的设备总数（与生产侧 finish 的
            // 「同一把锁内取 devicesSeen + trackerMacCount」等价：本用例每个 tracker 命中的身份唯一且 MAC 唯一，
            // 因此任意时刻恒有 trackerCount + unknownDevices == devicesSeen），
            // 单次 reportJson 在锁内取数保证同一快照不撕裂；跨快照只允许 trackerCount 不减、unknownDevices 不增。
            pool.execute {
                try {
                    latch.await()
                    var lastTrackers = 0
                    var lastUnknown = Int.MAX_VALUE
                    while (accepting.get()) {
                        val root = parse(session.reportJson(8000, expectedSeen))
                        val trackers = root["trackerCount"]!!.jsonPrimitive.int
                        val unknown = root["unknownDevices"]!!.jsonPrimitive.int
                        val coherent = unknown >= 0 &&
                            trackers + unknown == expectedSeen &&
                            trackers >= lastTrackers &&
                            unknown <= lastUnknown
                        if (!coherent) snapshotViolations.incrementAndGet()
                        lastTrackers = trackers
                        lastUnknown = unknown
                    }
                } catch (t: Throwable) {
                    readerError.set(t)
                } finally {
                    readerDone.countDown()
                }
            }
            for (t in 0 until threads) {
                pool.execute {
                    latch.await()
                    for (i in 0 until perThread) {
                        val mac = "AA:%02X:%02X:%02X:%02X:%02X".format(t, i ushr 8, i and 0xFF, 0x10, 0x20)
                        if (i % 2 == 0) {
                            // 同时作为「已见设备」与 tracker 命中
                            session.accept(mac, airTagHit("%016x".format(t * 1000L + i / 2)), -50 - (i % 30), i.toLong(), null)
                        } else {
                            session.accept(mac, null, -70, i.toLong(), null)
                        }
                    }
                    done.countDown()
                }
            }
            latch.countDown()
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS))
            accepting.set(false)
            assertTrue(readerDone.await(30, java.util.concurrent.TimeUnit.SECONDS))
            readerError.get()?.let { throw it }

            val root = parse(session.finish(8000))
            assertEquals(expectedSeen, root["devicesSeen"]!!.jsonPrimitive.int)
            assertEquals(expectedSeen / 2, root["trackerCount"]!!.jsonPrimitive.int)
            assertEquals(expectedSeen / 2, root["unknownDevices"]!!.jsonPrimitive.int)
            assertEquals(expectedSeen / 2, session.trackerMacCount())
            assertEquals(0, snapshotViolations.get())
        } finally {
            // 超时/断言失败路径也要停掉读线程并等待其退出，避免后台线程在测试结束后继续空转
            accepting.set(false)
            runCatching { readerDone.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            pool.shutdownNow()
        }
    }

    private fun parse(json: String) = Json.parseToJsonElement(json).jsonObject
}
