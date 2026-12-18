package com.dc.andagent.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * config.json 导入决策：修复「App 内自定义模型设置被外部 config.json 反复回退」。
 * 规则：
 *  - 文件签名未变 → skip（保留 App 内设置，不再每次 getSettings 覆盖）
 *  - 老版本升级首启（无签名）但本机已有设置 → adopt（只记签名不覆盖）
 *  - 全新安装（无设置）或 config.json 内容改动 → import
 */
class SettingsStoreConfigTest {

    @Test
    fun unchangedFileNeverOverridesInAppSettings() {
        assertEquals("skip", SettingsStore.configImportDecision("aaa", "aaa", hasSavedSettings = true))
        assertEquals("skip", SettingsStore.configImportDecision("aaa", "aaa", hasSavedSettings = false))
    }

    @Test
    fun editedFileReimports() {
        assertEquals("import", SettingsStore.configImportDecision("aaa", "bbb", hasSavedSettings = true))
        assertEquals("import", SettingsStore.configImportDecision("aaa", "bbb", hasSavedSettings = false))
    }

    @Test
    fun freshInstallImports() {
        assertEquals("import", SettingsStore.configImportDecision(null, "aaa", hasSavedSettings = false))
    }

    @Test
    fun upgradeWithExistingSettingsAdoptsInsteadOfOverwriting() {
        assertEquals("adopt", SettingsStore.configImportDecision(null, "aaa", hasSavedSettings = true))
    }
}
