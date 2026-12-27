package com.dc.andagent.scrcpy

/** 浮窗工具条的可测纯逻辑：系统键映射、成对注入序列、画质档位与显隐状态。 */
object MirrorToolbar {
    // Android KeyEvent 标准值
    const val KEY_BACK = 4
    const val KEY_HOME = 3
    const val KEY_APP_SWITCH = 187

    // 画质档位（scrcpy maxSize 最大边长）
    const val QUALITY_SD = 800
    const val QUALITY_HD = 1200

    /** 系统键必须 DOWN/UP 成对注入，顺序不可颠倒。 */
    fun systemKey(keycode: Int): List<ByteArray> = listOf(
        ScrcpyControl.keycode(ScrcpyControl.DOWN, keycode),
        ScrcpyControl.keycode(ScrcpyControl.UP, keycode),
    )

    /** 两档画质切换：标清 800 ↔ 高清 1200。 */
    fun nextQuality(current: Int): Int = if (current == QUALITY_HD) QUALITY_SD else QUALITY_HD

    /**
     * 工具条一行宽度预算（单位 dp）：默认窗宽 240dp，工具条浮层 rightMargin 44dp（避让 ◢ 缩放把手）
     * → 可用行宽 196dp。4 个 32dp 圆钮 128dp + 分隔线 1dp（左右 margin 各 4dp，共 9dp）
     * + 画质钮（两字 11sp≈22dp + 左右 padding 各 8dp=16dp，共 38dp）+ 浮层左右 padding 各 6dp（12dp）
     * ≈ 187dp ≤ 196dp。数字后缀移入 contentDescription，避免画质钮超宽裁切。
     */
    const val WINDOW_WIDTH_DP = 240
    const val TOOLBAR_RIGHT_MARGIN_DP = 44
    const val NAV_BUTTON_DP = 32
    const val DIVIDER_WIDTH_DP = 1
    const val DIVIDER_MARGIN_DP = 4
    const val QUALITY_TEXT_PADDING_DP = 8
    const val TOOLBAR_PADDING_DP = 6
    const val QUALITY_LABEL_CHAR_DP = 11
    const val QUALITY_LABEL_CHARS = 2

    fun toolbarAvailableWidthDp(): Int = WINDOW_WIDTH_DP - TOOLBAR_RIGHT_MARGIN_DP

    fun toolbarRowWidthDp(navButtonCount: Int, qualityTextDp: Int): Int =
        navButtonCount * NAV_BUTTON_DP +
            DIVIDER_WIDTH_DP + DIVIDER_MARGIN_DP * 2 +
            qualityTextDp + QUALITY_TEXT_PADDING_DP * 2 +
            TOOLBAR_PADDING_DP * 2

    /** 工具条单行是否放得下：由上面常量推导，4 钮 + 两字标签 = 187dp ≤ 196dp。 */
    fun toolbarFitsOneRow(navButtonCount: Int, qualityTextDp: Int): Boolean =
        toolbarRowWidthDp(navButtonCount, qualityTextDp) <= toolbarAvailableWidthDp()

    /** 紧凑两字标签（数字后缀移入 [qualityDescription]）。 */
    fun qualityLabel(maxSize: Int): String = if (maxSize >= QUALITY_HD) "高清" else "标清"

    /** 画质按钮的无障碍/长按描述，保留档位数字信息。 */
    fun qualityDescription(maxSize: Int): String =
        if (maxSize >= QUALITY_HD) "画质：高清 $QUALITY_HD，点击切换" else "画质：标清 $QUALITY_SD，点击切换"

    /** 工具条显隐：折叠(false) ↔ 展开(true)，点击标题栏箭头切换取反。 */
    fun toggled(expanded: Boolean): Boolean = !expanded

    /** 显隐的可见反馈：展开显示向上箭头，折叠显示向下箭头。 */
    fun toggleLabel(expanded: Boolean): String = if (expanded) "⌃" else "⌄"

    /** 工具条浮层展开时占一行的高度，折叠时为 0（R137 起浮层覆盖视频底部，不再改变浮窗总高）。 */
    fun extraHeightPx(expanded: Boolean, toolbarPx: Int): Int = if (expanded) toolbarPx else 0
}
