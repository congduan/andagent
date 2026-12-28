package com.dc.andagent.tools

import android.content.SharedPreferences
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R161: NfcTriggerStore 往返/上限/替换保留字段/KV 错误透传（纯 JVM 假 SharedPreferences）。 */
class NfcTriggerStoreTest {
    private val now = 1_700_000_000_000L
    private val uid = "04:A3:FF"

    private fun store(prefs: FakePrefs = FakePrefs(), clock: () -> Long = { now }): NfcTriggerStore =
        NfcTriggerStore(KvStore(prefs, null), clock)

    @Test fun upsertNewThenListAndGet() {
        val s = store()
        val t = NfcTriggerRules.newTrigger(uid, "桌面", "开灯", now)!!
        val r = s.upsert(t)
        assertNotNull(r.trigger)
        assertFalse(r.replaced)
        assertFalse(r.capReached)
        assertNull(r.storageError)
        assertEquals(listOf(t), s.list())
        assertEquals(t, s.get("04a3ff"))
        assertNull(s.get("bad"))
    }

    @Test fun upsertReplacePreservesOldCountersAndSetsEnabled() {
        var clock = now
        val s = store(clock = { clock })
        val t = NfcTriggerRules.newTrigger(uid, "旧", "旧指令", now)!!
        s.upsert(t)
        clock = now + 500
        s.recordRun(uid)
        s.setEnabled(uid, false)
        val replacement = NfcTriggerRules.newTrigger(uid, "新", "新指令", now + 999)!!
        val r = s.upsert(replacement)
        assertTrue(r.replaced)
        val saved = r.trigger!!
        assertEquals("新", saved.name)
        assertEquals("新指令", saved.prompt)
        assertTrue(saved.enabled)
        assertEquals(now, saved.createdAtMs)
        assertEquals(1, saved.runCount)
        assertEquals(now + 500, saved.lastRunAtMs)
        assertEquals(1, s.list().size)
    }

    @Test fun setEnabledAndRemoveAndRecordRun() {
        var clock = now
        val s = store(clock = { clock })
        val t = NfcTriggerRules.newTrigger(uid, "桌面", "开灯", now)!!
        s.upsert(t)
        assertFalse(s.setEnabled(uid, false)!!.enabled)
        assertTrue(s.setEnabled(uid, true)!!.enabled)
        clock = now + 123
        val ran = s.recordRun(uid)!!
        assertEquals(1, ran.runCount)
        assertEquals(now + 123, ran.lastRunAtMs)
        assertTrue(s.remove(uid))
        assertFalse(s.remove(uid))
        assertTrue(s.list().isEmpty())
        assertNull(s.recordRun(uid))
        assertNull(s.setEnabled(uid, true))
    }

    @Test fun tapUnregisteredDisabledAndRun() {
        var clock = now
        val s = store(clock = { clock })
        val unregistered = s.tap(uid)
        assertEquals(TapKind.UNREGISTERED, unregistered.kind)
        assertNull(unregistered.trigger)
        assertEquals(TapKind.UNREGISTERED, s.tap("bad").kind)

        val t = NfcTriggerRules.newTrigger(uid, "桌面", "开灯", now)!!
        s.upsert(t)
        s.setEnabled(uid, false)
        val disabled = s.tap(uid)
        assertEquals(TapKind.DISABLED, disabled.kind)
        assertEquals(false, disabled.trigger!!.enabled)
        val afterDisabled = s.get(uid)!!
        assertEquals(0, afterDisabled.runCount)
        assertNull(afterDisabled.lastRunAtMs)

        s.setEnabled(uid, true)
        clock = now + 777
        val ran = s.tap(uid)
        assertEquals(TapKind.RUN, ran.kind)
        assertEquals(1, ran.trigger!!.runCount)
        assertEquals(now + 777, ran.trigger!!.lastRunAtMs)
        val stored = s.get(uid)!!
        assertEquals(1, stored.runCount)
        assertEquals(now + 777, stored.lastRunAtMs)
    }

    @Test fun tapSaveFailureReturnsSaveFailedWithoutMutatingRegistry() {
        val s = store(clock = { now })
        val uids = listOf(uid) + (1..NfcTriggerRules.MAX_TRIGGERS - 1).map { "%02X".format(it) }
        for (i in uids.indices) {
            val r = s.upsert(NfcTriggerRules.newTrigger(uids[i], "n${i + 1}", "x".repeat(1000), now)!!)
            assertNull(r.storageError)
            assertNotNull(r.trigger)
        }
        fun outerSize(list: List<NfcTriggerRules.Trigger>): Int =
            JsonPrimitive(NfcTriggerRules.encodeRegistry(list)).toString().toByteArray(Charsets.UTF_8).size
        // 调到距离 64KB 上限仅剩 8 字节：tap() 把 lastRunAtMs 从 null 改为 13 位数字会超限。
        val target = KvStore.MAX_VALUE_BYTES - 8
        val delta = target - outerSize(s.list())
        assertTrue("基线注册表应低于目标大小", delta > 0)
        val perAdd = delta / uids.size
        val rem = delta % uids.size
        s.list().forEachIndexed { idx, t ->
            val newLen = t.prompt.length + perAdd + if (idx == 0) rem else 0
            val r = s.upsert(t.copy(prompt = "x".repeat(newLen)))
            assertNull(r.storageError)
            assertNotNull(r.trigger)
        }
        assertEquals(target, outerSize(s.list()))

        val before = s.get(uid)!!
        assertEquals(0, before.runCount)
        assertNull(before.lastRunAtMs)
        val r = s.tap(uid)
        assertEquals(TapKind.SAVE_FAILED, r.kind)
        assertEquals(before, r.trigger)
        assertNotNull(r.saveError)
        assertTrue(r.saveError!!.isNotBlank())
        val after = s.list().first { it.uid == uid }
        assertEquals(0, after.runCount)
        assertNull(after.lastRunAtMs)
    }

    @Test fun invalidUidIsTreatedAsMissing() {
        val s = store()
        assertNull(s.get("not-hex"))
        assertNull(s.setEnabled("not-hex", true))
        assertFalse(s.remove("not-hex"))
        assertNull(s.recordRun("not-hex"))
        val bad = s.upsert(NfcTriggerRules.newTrigger(uid, null, "x", now)!!.copy(uid = "bad"))
        assertNull(bad.trigger)
    }

    @Test fun capReachedBlocksNewButAllowsReplace() {
        val s = store()
        for (i in 1..NfcTriggerRules.MAX_TRIGGERS) {
            val u = "%02X".format(i)
            val r = s.upsert(NfcTriggerRules.newTrigger(u, "n$i", "p$i", now)!!)
            assertNull(r.storageError)
            assertNotNull(r.trigger)
        }
        assertEquals(NfcTriggerRules.MAX_TRIGGERS, s.list().size)
        val overflow = s.upsert(NfcTriggerRules.newTrigger("FF", "overflow", "p", now)!!)
        assertTrue(overflow.capReached)
        assertNull(overflow.trigger)
        val replaced = s.upsert(NfcTriggerRules.newTrigger("01", "renamed", "new", now)!!)
        assertTrue(replaced.replaced)
        assertNotNull(replaced.trigger)
        assertEquals(NfcTriggerRules.MAX_TRIGGERS, s.list().size)
    }

    @Test fun kvWriteOver64kbSurfacesStorageError() {
        val s = store()
        val bigPrompt = "x".repeat(NfcTriggerRules.MAX_PROMPT_CHARS)
        var sawError = false
        for (i in 1..NfcTriggerRules.MAX_TRIGGERS) {
            val u = "%02X".format(i)
            val r = s.upsert(NfcTriggerRules.newTrigger(u, "n$i", bigPrompt, now)!!)
            if (r.storageError != null) {
                sawError = true
                assertNull(r.trigger)
                assertTrue(r.storageError!!.contains("64KB"))
                break
            }
        }
        assertTrue("应在大 prompt 累加超 64KB 时透出 storageError", sawError)
        // 失败的那次没有写进去。
        assertTrue(s.list().size < NfcTriggerRules.MAX_TRIGGERS)
    }

    @Test fun persistedJsonIsReadableAfterNewStoreInstance() {
        val prefs = FakePrefs()
        val t = NfcTriggerRules.newTrigger(uid, "桌面", "开灯", now)!!
        store(prefs).upsert(t)
        val reopened = store(prefs)
        assertEquals(listOf(t), reopened.list())
        val raw = prefs.getString("nfc_triggers:registry", null)
        assertNotNull(raw)
        assertTrue(raw!!.contains("04:A3:FF"))
    }

    /** In-memory SharedPreferences: enough surface for KvStore, no Android runtime. */
    private class FakePrefs : SharedPreferences {
        private val values = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(values)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class FakeEditor(private val values: MutableMap<String, Any?>) : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removals = linkedSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor =
            apply { pending[key!!] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
            apply { pending[key!!] = values }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { pending[key!!] = value }
        override fun remove(key: String?): SharedPreferences.Editor = apply { removals += key!! }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clearAll) values.clear()
            removals.forEach { values.remove(it) }
            values.putAll(pending)
        }
    }
}
