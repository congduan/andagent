package com.dc.andagent.terminal

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import com.dc.andagent.R

/**
 * R83②：附加键行视图（代码构建 8 个按钮，不在 layout XML 里塞 Button）。
 * 点击回调 onKey(action)；CTRL 粘滞状态由 setControlLatched 高亮。
 */
class ExtraKeysView(context: Context) : LinearLayout(context) {

    /** 回调接口：按键→action，由 Activity 把 payload 写进当前活跃 session。 */
    fun interface OnKeyListener {
        fun onKey(action: ExtraKeyAction)
    }

    private var listener: OnKeyListener = OnKeyListener {}

    fun setOnKeyListener(listener: OnKeyListener) {
        this.listener = listener
    }

    private val ctrlButton: Button

    private val normalBg = Color.parseColor("#171B23")
    private val latchedBg = Color.parseColor("#26304A")
    private val textColor = Color.parseColor("#DDE2EC")
    private val accentColor = Color.parseColor("#7F9BFF")

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#0F1218"))
        setPadding(dp(8), dp(6), dp(8), dp(6))

        addKey("ESC", ExtraKeyAction.ESC, R.string.terminal_key_esc)
        addKey("TAB", ExtraKeyAction.TAB, R.string.terminal_key_tab)
        ctrlButton = addKey("CTRL", ExtraKeyAction.CTRL, R.string.terminal_key_ctrl)
        addKey("↑", ExtraKeyAction.UP, R.string.terminal_key_up)
        addKey("↓", ExtraKeyAction.DOWN, R.string.terminal_key_down)
        addKey("←", ExtraKeyAction.LEFT, R.string.terminal_key_left)
        addKey("→", ExtraKeyAction.RIGHT, R.string.terminal_key_right)
        setControlLatched(false)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun addKey(label: String, action: ExtraKeyAction, descRes: Int): Button {
        val button = Button(context).apply {
            text = label
            contentDescription = context.getString(descRes)
            isAllCaps = false
            textSize = 12f
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            typeface = Typeface.create("monospace", Typeface.NORMAL)
            letterSpacing = 0.02f
            setTextColor(textColor)
            setBackgroundResource(R.drawable.terminal_keycap)
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
            setOnClickListener { listener.onKey(action) }
        }
        addView(button)
        return button
    }

    /** CTRL 粘滞状态变化时刷新按钮高亮。 */
    fun setControlLatched(latched: Boolean) {
        ctrlButton.setBackgroundResource(if (latched) R.drawable.terminal_keycap_active else R.drawable.terminal_keycap)
        ctrlButton.setTextColor(if (latched) accentColor else textColor)
        ctrlButton.isSelected = latched
    }
}
