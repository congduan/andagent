package com.dc.andagent.tools

import android.content.Intent
import android.nfc.NfcAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** R161: 碰卡两段式路由（纯决策 → 去重后提交）测试。 */
@RunWith(RobolectricTestRunner::class)
class NfcTapRouteTest {
    private val uid = "04:A3"
    private val now = 1_700_000_000_000L

    @Before
    fun reset() {
        NfcTagCache.clear()
    }

    private fun store(): NfcTriggerStore = NfcTriggerStore(RuntimeEnvironment.getApplication())

    private fun nfcIntent(): Intent = Intent(NfcAdapter.ACTION_TAG_DISCOVERED).apply {
        putExtra(NfcAdapter.EXTRA_ID, byteArrayOf(0x04, 0xA3.toByte()))
    }

    @Test
    fun extraIdOnlyIntentWithoutTagDoesNotTriggerStickerRoute() {
        val s = store()
        val t = NfcTriggerRules.newTrigger(uid, "桌面", "开灯", now)!!
        s.upsert(t)
        val intent = nfcIntent()
        val route = nfcTapRoute(intent, s)
        assertTrue("仅 EXTRA_ID 应回落 Legacy：$route", route is NfcTapRoute.Legacy)
        val prompt = buildNfcPrompt(intent, s)!!
        assertFalse(prompt.contains("请直接执行以下预设指令"))
        assertFalse(prompt == NfcTriggerRules.runPrompt(t))
        assertEquals(0, s.get(uid)!!.runCount)
    }

    @Test
    fun nonNfcActionReturnsNull() {
        val s = store()
        assertNull(nfcTapRoute(Intent(Intent.ACTION_VIEW), s))
    }

    @Test
    fun consumedExtraReturnsNull() {
        val s = store()
        val intent = nfcIntent().apply {
            putExtra(NFC_CONSUMED_BY_READ_EXTRA, true)
        }
        assertNull(nfcTapRoute(intent, s))
    }

    @Test
    fun commitTriggerFollowsRunThenDisabledThenUnregistered() {
        val s = store()
        val t = NfcTriggerRules.newTrigger(uid, "贴纸", "原始指令", now)!!
        s.upsert(t)
        val intent = nfcIntent()

        val first = commitNfcTap(intent, NfcTapRoute.Trigger(uid), s)!!
        assertEquals(NfcTriggerRules.runPrompt(t), first)
        assertTrue(first.contains("原始指令"))
        assertEquals(1, s.get(uid)!!.runCount)

        s.setEnabled(uid, false)
        val disabled = commitNfcTap(intent, NfcTapRoute.Trigger(uid), s)
        assertEquals(NfcTriggerRules.disabledPrompt(s.get(uid)!!), disabled)
        assertFalse(disabled!!.contains("请直接执行以下预设指令"))
        assertFalse(disabled.contains("原始指令"))
        assertEquals(1, s.get(uid)!!.runCount)

        s.remove(uid)
        val unregistered = commitNfcTap(intent, NfcTapRoute.Trigger(uid), s)
        assertEquals(NfcTriggerRules.unregisteredPrompt(null, uid), unregistered)
    }

    /** 路由决策与提交之间同 UID 被重新登记：提交必须执行新绑定、不能执行路由时看到的旧指令。 */
    @Test
    fun commitUsesLatestBindingNotRouteSnapshot() {
        val s = store()
        s.upsert(NfcTriggerRules.newTrigger(uid, "贴纸", "旧指令A", now)!!)
        val route = NfcTapRoute.Trigger(uid)
        s.upsert(NfcTriggerRules.newTrigger(uid, "贴纸", "新指令B", now + 1000)!!)
        val prompt = commitNfcTap(nfcIntent(), route, s)!!
        assertTrue("应使用提交时锁内确认的新指令：$prompt", prompt.contains("新指令B"))
        assertFalse("不得执行旧指令：$prompt", prompt.contains("旧指令A"))
        assertEquals(NfcTriggerRules.runPrompt(s.get(uid)!!), prompt)
        assertEquals(1, s.get(uid)!!.runCount)
    }

    /** 不带 store 的 Trigger 路由绝不执行（兜底返回未登记提示词）。 */
    @Test
    fun commitTriggerWithoutStoreNeverExecutes() {
        val prompt = commitNfcTap(nfcIntent(), NfcTapRoute.Trigger(uid), null)
        assertEquals(NfcTriggerRules.unregisteredPrompt(null, uid), prompt)
    }
}
