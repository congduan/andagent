package com.dc.andagent.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.dc.andagent.R
import com.dc.andagent.shell.AndagentTermuxPaths
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

/**
 * R83②：独立全屏终端页（真 pty）第二轮 —— 附加键行、多 tab、音量键修饰键、字号持久化。
 *
 * 每个 tab 持有自己的 TerminalSession + TerminalView + TerminalClient，全部叠放在
 * terminalContainer（FrameLayout）内：切 tab = bringToFront()，其余视图保持 VISIBLE 且
 * 尺寸不变，故并行会话的 pty winsize 不丢、进程照常运行。
 *
 * 生命周期沿用 R83① 最简口径：onPause 只落盘不杀会话；finish() → onDestroy 对每个
 * pid>0 的会话 finishIfRunning()（SIGKILL），保留 a2c1efd 的 pid>0 铁律（防 kill(0)
 * 误杀应用进程组）。scrollback 不恢复、pty 进程无法跨进程死亡存活，如实标注。
 */
class TerminalActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var wrapButton: Button
    private lateinit var terminalContainer: FrameLayout
    private lateinit var tabContainer: LinearLayout
    private lateinit var extraKeysSlot: FrameLayout
    private lateinit var extraKeysView: ExtraKeysView

    private lateinit var prefs: TerminalPrefs
    private var autoWrap: Boolean = true
    private val tabState = TerminalTabState()
    private val codec = ExtraKeysCodec() // 全 Activity 共享的 CTRL 粘滞状态

    /** tabId → 该 tab 的会话 / 视图 / client。 */
    private data class TabBinding(
        val id: Int,
        val session: TerminalSession,
        val view: TerminalView,
        val client: TerminalClient,
        val scroll: HorizontalScrollView,
    )

    private val bindings = LinkedHashMap<Int, TabBinding>()

    private var fontSizeDp: Int = ExtraKeysCodec.DEFAULT_FONT_DP
    /** R147：JetBrains Mono Regular（资产缺失时回退 Typeface.MONOSPACE，never-crash）。 */
    private lateinit var terminalTypeface: Typeface
    private lateinit var defaultTitle: String
    private lateinit var shellPath: String
    private lateinit var homePath: String
    private lateinit var envArray: Array<String>

    private val chipTextColor = Color.parseColor("#8B93A3")
    private val activeChipTextColor = Color.parseColor("#E9EDF5")
    private val accentColor = Color.parseColor("#7F9BFF")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_terminal)

        statusView = findViewById(R.id.terminal_status)
        terminalContainer = findViewById(R.id.terminal_container)
        tabContainer = findViewById(R.id.terminal_tab_container)
        extraKeysSlot = findViewById(R.id.terminal_extra_keys_slot)

        defaultTitle = getString(R.string.terminal_title)
        prefs = TerminalPrefs.from(this)
        fontSizeDp = prefs.readFontSizeDp()
        autoWrap = prefs.readAutoWrap()

        // R147：内置 JetBrains Mono（OFL-1.1）。createFromAsset 资产缺失会抛异常，
        // loadOrFallback 统一兜底到系统等宽字体；常规加载异常（IOException 等）回退，
        // 极端 Error（如 OOM）不在此吞掉。
        terminalTypeface = TerminalFonts.loadOrFallback(Typeface.MONOSPACE) {
            Typeface.createFromAsset(assets, TerminalFonts.assetPath(TerminalFonts.REGULAR_FILE))
        }

        findViewById<Button>(R.id.terminal_font_minus).setOnClickListener { changeFontSize(-FONT_STEP) }
        findViewById<Button>(R.id.terminal_font_plus).setOnClickListener { changeFontSize(FONT_STEP) }
        wrapButton = findViewById(R.id.terminal_wrap)
        wrapButton.setOnClickListener { toggleAutoWrap() }
        updateWrapButton()
        findViewById<Button>(R.id.terminal_close).setOnClickListener { finish() }

        extraKeysView = ExtraKeysView(this)
        extraKeysSlot.addView(
            extraKeysView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
        )
        extraKeysView.setOnKeyListener { action -> onExtraKey(action) }

        val paths = AndagentTermuxPaths(this)
        if (!paths.bash.canExecute()) {
            statusView.text = getString(R.string.terminal_not_ready)
            return
        }
        paths.home.mkdirs()
        shellPath = paths.bash.path
        homePath = paths.home.path
        envArray = TerminalSessionConfig.buildEnvironment(paths.environment)

        // 按持久化的数量重建 tab（只恢复数量，不恢复 scrollback / pty 进程）。
        val ids = tabState.initialize(prefs.readTabCount())
        for (id in ids) createTab(id)
        applyFontSize()
        applyAutoWrap()
        prefs.writeTabCount(tabState.size)
        refreshTabBar()
        activateCurrentTab()
    }

    // ---------------- tab 生命周期 ----------------

    private fun createTab(id: Int) {
        val view = TerminalView(this, null).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(Color.parseColor("#0B0D11"))
        }
        val client = TerminalClient(view)
        view.setTerminalViewClient(client)
        val session = TerminalSession(
            shellPath,
            homePath,
            // termux.c 的 execvp(cmd, argv) 直接消费该数组，argv[0] 必须是程序名。
            // R83①b：GNU bash 的 long options 必须在 short options 之前——
            // "-i --noprofile" 会让 bash 报「--: invalid option」（服务器复现实锤）。
            arrayOf(shellPath, "--noprofile", "--norc", "-i"),
            envArray,
            TRANSCRIPT_ROWS,
            client,
        )
        view.attachSession(session)
        val scroll = HorizontalScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            setBackgroundColor(Color.parseColor("#0B0D11"))
        }
        scroll.addView(
            view,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        terminalContainer.addView(scroll)
        bindings[id] = TabBinding(id, session, view, client, scroll)
    }

    private fun addTab() {
        val newId = tabState.add() ?: return // 到达上限 5，静默忽略
        createTab(newId)
        applyFontSize()
        applyAutoWrap()
        prefs.writeTabCount(tabState.size)
        activateCurrentTab()
    }

    private fun selectTab(index: Int) {
        if (!tabState.select(index)) return
        activateCurrentTab()
    }

    private fun closeTab(index: Int) {
        when (val result = tabState.close(index)) {
            is TerminalTabState.CloseResult.LastTab -> {
                // 末位 tab：不改状态，直接 finish()，会话由 onDestroy 统一回收。
                prefs.writeTabCount(tabState.size)
                finish()
            }
            is TerminalTabState.CloseResult.Removed -> {
                bindings.remove(result.closedId)?.let { binding ->
                    if (binding.session.getPid() > 0) binding.session.finishIfRunning()
                    terminalContainer.removeView(binding.scroll)
                    binding.view.removeCallbacks(showKeyboardRunnable)
                }
                prefs.writeTabCount(tabState.size)
                activateCurrentTab()
            }
            is TerminalTabState.CloseResult.Invalid -> Unit
        }
    }

    /** 把活跃 tab 的视图提到最前、聚焦、刷新 tab 条与状态行、唤起键盘。 */
    private fun activateCurrentTab() {
        val binding = tabState.activeTabId?.let { bindings[it] } ?: return
        binding.scroll.bringToFront()
        binding.view.requestFocus()
        refreshTabBar()
        updateStatus()
        binding.view.post(showKeyboardRunnable)
    }

    /** tab 条：每个 tab 一个圆角 chip（短按切换、长按关闭）+ "+"，整体动态重建。 */
    private fun refreshTabBar() {
        tabContainer.removeAllViews()
        for ((index, tab) in tabState.tabs.withIndex()) {
            val tabId = tab.id
            val active = index == tabState.activeIndex
            val chip = Button(this).apply {
                text = (index + 1).toString()
                contentDescription = getString(R.string.terminal_tab_label, index + 1) + ". " +
                    getString(R.string.terminal_tab_hint)
                isAllCaps = false
                textSize = 14f
                minimumWidth = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                includeFontPadding = false
                stateListAnimator = null
                elevation = 0f
                typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) activeChipTextColor else chipTextColor)
                setBackgroundResource(if (active) R.drawable.terminal_chip_active else R.drawable.terminal_chip)
                isSelected = active
                setOnClickListener {
                    val idx = tabState.tabs.indexOfFirst { it.id == tabId }
                    if (idx >= 0) selectTab(idx)
                }
                setOnLongClickListener {
                    val idx = tabState.tabs.indexOfFirst { it.id == tabId }
                    if (idx >= 0) closeTab(idx)
                    true
                }
            }
            val lp = LinearLayout.LayoutParams(dp(44), dp(36))
            lp.marginStart = dp(3)
            lp.marginEnd = dp(3)
            tabContainer.addView(chip, lp)
        }
        val addButton = Button(this).apply {
            text = getString(R.string.terminal_new_tab_label)
            contentDescription = getString(R.string.terminal_new_tab)
            isAllCaps = false
            textSize = 16f
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            isEnabled = !tabState.isAtCap
            setTextColor(accentColor)
            alpha = if (isEnabled) 1f else 0.35f
            setBackgroundResource(R.drawable.terminal_chip)
            setOnClickListener { addTab() }
        }
        val addLp = LinearLayout.LayoutParams(dp(44), dp(36))
        addLp.marginStart = dp(3)
        addLp.marginEnd = dp(3)
        tabContainer.addView(addButton, addLp)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    /** 自动换行开关：作用于每个 tab 的 emulator，状态持久化。 */
    private fun toggleAutoWrap() {
        autoWrap = !autoWrap
        prefs.writeAutoWrap(autoWrap)
        applyAutoWrap()
        updateWrapButton()
        android.widget.Toast.makeText(
            this,
            if (autoWrap) getString(R.string.terminal_wrap_on_toast) else getString(R.string.terminal_wrap_off_toast),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    /**
     * 自动换行关闭时：给终端一个宽的虚拟画布（默认 WIDE_COLUMNS 列），外面套 HorizontalScrollView
     * 横向滚动，这样长行完整保留而不是在屏幕右边界被覆盖截断；开启时回到视口宽度。
     */
    private fun applyAutoWrap() {
        for (binding in bindings.values) {
            binding.session.emulator?.setAutoWrapEnabled(autoWrap)
            applyWrapLayout(binding)
            binding.view.onScreenUpdated()
        }
    }

    private fun applyWrapLayout(binding: TabBinding) {
        val baseWidth = terminalContainer.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        if (autoWrap) {
            binding.view.setForcedWidth(0)
            binding.scroll.scrollTo(0, 0)
        } else {
            val fontWidth = binding.view.fontWidth
            val width = if (fontWidth <= 0f) baseWidth else (fontWidth * WIDE_COLUMNS).toInt().coerceAtLeast(baseWidth)
            binding.view.setForcedWidth(width)
        }
    }

    private fun updateWrapButton() {
        if (!::wrapButton.isInitialized) return
        wrapButton.setBackgroundResource(if (autoWrap) R.drawable.terminal_chip_active else R.drawable.terminal_chip)
        wrapButton.setTextColor(if (autoWrap) accentColor else chipTextColor)
        wrapButton.isSelected = autoWrap
    }

    // ---------------- 活跃会话 / 状态 ----------------

    private fun activeSession(): TerminalSession? = tabState.activeTabId?.let { bindings[it] }?.session
    private fun activeView(): TerminalView? = tabState.activeTabId?.let { bindings[it] }?.view
    private fun hasActiveSession(): Boolean = activeSession() != null

    private fun updateStatus() {
        statusView.text = TerminalSessionConfig.sessionTitle(activeSession()?.title, defaultTitle)
    }

    /**
     * CTRL 粘滞被 TerminalViewClient.readControlKey() 消费后回调：只熄灭附加键行 CTRL 高亮，
     * 不动 codec 状态（codec 已在 readControlKey 内自行清位），避免用户误判「再按一次是取消」。
     */
    private fun onControlLatchConsumed() {
        extraKeysView.setControlLatched(false)
    }

    /** 附加键行 / 音量上键回调：payload 写进当前活跃 session。 */
    private fun onExtraKey(action: ExtraKeyAction) {
        if (action == ExtraKeyAction.CTRL) {
            extraKeysView.setControlLatched(codec.onControlKey())
            return
        }
        // 方向键按应用光标模式在 CSI/SS3 间切换，与真实方向键（TerminalView.java:843）一致。
        val applicationCursorKeys = activeSession()?.emulator?.isCursorKeysApplicationMode() ?: false
        val payload = ExtraKeysCodec.payload(action, applicationCursorKeys) ?: return
        activeSession()?.write(payload)
    }

    // ---------------- 字号 ----------------

    private fun applyFontSize() {
        val px = (fontSizeDp * resources.displayMetrics.density).toInt().coerceAtLeast(MIN_FONT_PX)
        for (binding in bindings.values) {
            // R147：TerminalView 的 mRenderer 初始为 null，setTextSize 会先建 renderer；
            // setTypeface 内部读取 mRenderer.mTextSize，必须排在其后，否则 NPE。
            // setTypeface 重建 renderer 并按新字体重新度量（advance/行距/asciiMeasures），
            // 且保留 mTextSize；setTextSize 也保留 mTypeface，故 A+/A-、pinch、新建 tab
            // 切换字号后仍使用同一 JetBrains Mono。CJK 回退字形宽度由 renderer 的
            // fontWidthMismatch / WcWidth 缩放机制处理，不在此改动。
            binding.view.setTextSize(px)
            binding.view.setTypeface(terminalTypeface)
        }
        // 字号变化会改变字体宽度；不换行模式下宽画布需要按新字宽重算，否则列数会被压回视口。
        if (!autoWrap) applyAutoWrap()
    }

    private fun changeFontSize(delta: Int) {
        val next = ExtraKeysCodec.clampFontSize(fontSizeDp + delta)
        if (next == fontSizeDp) return
        fontSizeDp = next
        applyFontSize()
        prefs.writeFontSizeDp(fontSizeDp)
    }

    /** TerminalViewClient.onScale：A4 证伪后的自持状态实现，pinch 结果同样真实落盘。 */
    private fun handleScale(scale: Float): Float = when {
        scale >= SCALE_UP -> {
            changeFontSize(PINCH_STEP)
            1f // 重置累计缩放因子，下一次 pinch 事件重新累积
        }
        scale <= SCALE_DOWN -> {
            changeFontSize(-PINCH_STEP)
            1f
        }
        else -> scale
    }

    // ---------------- 键盘 / 音量键 ----------------

    /** 建议 1（Codex review）：具名 Runnable，销毁时可撤销。 */
    private val showKeyboardRunnable = Runnable { showKeyboard() }

    private fun showKeyboard() {
        val view = activeView() ?: return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    /**
     * 音量下键 = CTRL（粘滞，同 CTRL 按钮）；音量上键 = ESC（直接写入 payload）。
     * 会话活跃时返回 true 吞掉音量事件；无会话（bash 未就绪）时不拦截，交回系统调音量。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (hasActiveSession()) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.repeatCount == 0) {
                        extraKeysView.setControlLatched(codec.onControlKey())
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.repeatCount == 0) onExtraKey(ExtraKeyAction.ESC)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (hasActiveSession() &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    // ---------------- 生命周期 ----------------

    override fun onPause() {
        prefs.writeFontSizeDp(fontSizeDp)
        prefs.writeTabCount(tabState.size)
        super.onPause()
    }

    override fun onDestroy() {
        // 保留 pid>0 铁律：initializeEmulator 之前 mShellPid 为 0，finishIfRunning()
        // 会 kill(0, SIGKILL) 误杀应用进程组。回收所有 tab 的会话。
        for (binding in bindings.values) {
            if (binding.session.getPid() > 0) binding.session.finishIfRunning()
            binding.view.removeCallbacks(showKeyboardRunnable)
        }
        bindings.clear()
        super.onDestroy()
    }

    private fun clipboard(): ClipboardManager? =
        getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    /**
     * 每个 tab 一个 client 实例，绑定各自的 view（onTextChanged → view.onScreenUpdated）。
     * 故意不让 Activity 自身实现：TerminalViewClient.onKeyUp(Int,KeyEvent) 会与
     * Activity 的同名方法撞车并改变系统按键分发（R83① 既有结论）。
     * CTRL 粘滞由共享的 codec 提供，readControlKey() 返回并消费。
     */
    private inner class TerminalClient(private val view: TerminalView) :
        TerminalSessionClient, TerminalViewClient {

        // ---------------- TerminalSessionClient ----------------

        override fun onTextChanged(changedSession: TerminalSession) {
            view.onScreenUpdated()
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            if (changedSession === activeSession()) updateStatus()
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {
            if (finishedSession === activeSession()) {
                statusView.text = TerminalSessionConfig.exitMessage(finishedSession.exitStatus)
            }
        }

        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            clipboard()?.setPrimaryClip(ClipData.newPlainText("terminal", text))
        }

        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val clip = clipboard()?.primaryClip ?: return
            if (clip.itemCount == 0) return
            val text = clip.getItemAt(0).coerceToText(this@TerminalActivity)?.toString() ?: return
            session.write(text)
        }

        override fun onBell(session: TerminalSession) {}

        override fun onColorsChanged(session: TerminalSession) {
            view.onScreenUpdated()
        }

        override fun onTerminalCursorStateChange(state: Boolean) {}

        override fun getTerminalCursorStyle(): Int? = null

        // ---------------- TerminalViewClient ----------------

        override fun onScale(scale: Float): Float = handleScale(scale)

        override fun onSingleTapUp(e: MotionEvent) {
            view.requestFocus()
            showKeyboard()
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = false
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) {}
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
        override fun onLongPress(event: MotionEvent): Boolean = false
        override fun readControlKey(): Boolean {
            val consumed = codec.readControlKey()
            if (consumed) onControlLatchConsumed() // 只刷 CTRL 按钮 UI，不动 codec 状态
            return consumed
        }
        override fun readAltKey(): Boolean = false
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
        override fun onEmulatorSet() {}

        // ---------------- 两个接口共用的日志出口 ----------------

        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
            Log.e(tag, message, e)
        }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, e.message ?: tag, e) }
    }

    private companion object {
        const val TRANSCRIPT_ROWS = 2000
        const val FONT_STEP = 2
        const val PINCH_STEP = 1
        const val MIN_FONT_PX = 8
        const val WIDE_COLUMNS = 200
        const val SCALE_UP = 1.15f
        const val SCALE_DOWN = 0.85f
    }
}
