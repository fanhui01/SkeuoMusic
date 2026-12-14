package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.dp

/**
 * 内置排障面板（仅 debug 版挂载）。
 *
 * 用户只有手机、拿不到 logcat，所以把"开始记录 → 复现 → 打点 → 停止 → 复制/另存"
 * 全放在这里，日志本身落在 App 私有外部目录（无需存储权限）。
 */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class LogPanel(private val act: Activity) : FrameLayout(act) {

    private val status = TextView(act)
    private val body = TextView(act)
    private val scroll = ScrollView(act)
    private val startBtn = chip(act.getString(R.string.log_start_recording), true)
    private val markBtn = chip(act.getString(R.string.log_mark), false)
    private val clearBtn = chip(act.getString(R.string.log_clear), false)
    private val copyBtn = chip(act.getString(R.string.log_copy_log), false)
    private val shareBtn = chip(act.getString(R.string.log_share), false)
    private val saveBtn = chip(act.getString(R.string.log_save_as), false)
    private val cookieBtn = chip(act.getString(R.string.log_copy_cookie), false)

    private val handler = Handler(Looper.getMainLooper())

    /** 面板关闭时通知外层（把 LOG 小圆键放回来） */
    var onClose: (() -> Unit)? = null
    private val ticker = object : Runnable {
        override fun run() {
            if (visibility != VISIBLE) return
            render()
            handler.postDelayed(this, 700L)
        }
    }

    init {
        setBackgroundColor(0xF0121416.toInt())
        isClickable = true

        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF1B1E21.toInt())
                cornerRadius = dp(14f).toFloat()
                setStroke(dp(1f), 0xFF3A4046.toInt())
            }
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        }

        // 标题 + 关闭
        val head = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(act).apply {
            text = act.getString(R.string.log_title)
            setTextColor(0xFFE8EAED.toInt())
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(chip(act.getString(R.string.log_close), false).apply {
            setOnClickListener { close() }
        }, LinearLayout.LayoutParams(dp(58f), dp(30f)).apply { marginStart = dp(6f) })
        card.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        status.apply {
            setTextColor(0xFF9AA3AB.toInt())
            textSize = 10.5f
            setPadding(0, dp(6f), 0, dp(6f))
        }
        card.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 按钮两行
        val row1 = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        for (b in listOf(startBtn, markBtn, clearBtn)) {
            row1.addView(b, LinearLayout.LayoutParams(0, dp(36f), 1f).apply { marginEnd = dp(6f) })
        }
        row1.addView(View(act), LinearLayout.LayoutParams(dp(4f), 1))
        card.addView(row1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val row2 = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        for (b in listOf(copyBtn, shareBtn, saveBtn)) {
            row2.addView(b, LinearLayout.LayoutParams(0, dp(36f), 1f).apply { marginEnd = dp(6f) })
        }
        card.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 仅调试版：把登录 Cookie 复制出来，便于开发者在本地复现接口问题
        card.addView(cookieBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34f)).apply {
            topMargin = dp(6f)
        })

        // 日志正文：等宽 + 深色终端风
        body.apply {
            typeface = Typeface.MONOSPACE
            textSize = 9f
            setTextColor(0xFFB7E1C0.toInt())
            setLineSpacing(0f, 1.05f)
            setBackgroundColor(0xFF0D0F10.toInt())
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            movementMethod = ScrollingMovementMethod()
            setTextIsSelectable(true)
        }
        scroll.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scroll.setBackgroundColor(0xFF0D0F10.toInt())
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        card.addView(TextView(act).apply {
            text = act.getString(R.string.log_tip)
            setTextColor(0xFF7D858D.toInt())
            textSize = 9.5f
            setPadding(0, dp(6f), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            leftMargin = dp(10f)
            rightMargin = dp(10f)
            topMargin = dp(20f)
            bottomMargin = dp(14f)
        })

        startBtn.setOnClickListener {
            if (BugLog.recording) {
                BugLog.stop()
            } else {
                val f = BugLog.start(act)
                if (f == null) android.widget.Toast.makeText(act, act.getString(R.string.log_toast_create_failed), android.widget.Toast.LENGTH_SHORT).show()
            }
            render()
        }
        markBtn.setOnClickListener {
            BugLog.mark()
            render()
        }
        clearBtn.setOnClickListener {
            BugLog.clear()
            render()
        }
        cookieBtn.setOnClickListener {
            val c = com.skeuo.music.util.Prefs.cookie
            if (c.isEmpty()) {
                android.widget.Toast.makeText(act, act.getString(R.string.log_toast_no_cookie), android.widget.Toast.LENGTH_SHORT).show()
            } else {
                try {
                    val cm = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("cookie", c))
                    android.widget.Toast.makeText(
                        act, act.getString(R.string.log_toast_cookie_copied, c.length), android.widget.Toast.LENGTH_LONG
                    ).show()
                } catch (t: Throwable) {
                    android.widget.Toast.makeText(act, act.getString(R.string.log_toast_copy_failed_reason, t.message.toString()), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }

        copyBtn.setOnClickListener {
            val n = BugLog.copy(act)
            android.widget.Toast.makeText(
                act,
                if (n >= 0) act.getString(R.string.log_toast_copied_count, n) else act.getString(R.string.log_toast_copy_failed),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        shareBtn.setOnClickListener { BugLog.share(act) }
        saveBtn.setOnClickListener {
            try { BugLog.saveAs(act) } catch (t: Throwable) { }
        }

        visibility = GONE
    }

    fun open() {
        visibility = VISIBLE
        render()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun close() {
        visibility = GONE
        handler.removeCallbacks(ticker)
        onClose?.invoke()
    }

    override fun onDetachedFromWindow() {
        // debug 面板挂在 Activity 上；不摘 ticker 会把整棵 View 树留到进程结束
        handler.removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    fun isOpen(): Boolean = visibility == VISIBLE

    private fun render() {
        startBtn.text = if (BugLog.recording) act.getString(R.string.log_stop_recording) else act.getString(R.string.log_start_recording)
        status.text = buildString {
            append(if (BugLog.recording) act.getString(R.string.log_status_recording) else act.getString(R.string.log_status_idle))
            append(act.getString(R.string.log_status_lines, BugLog.lineCount()))
            val p = BugLog.path()
            if (p.isNotEmpty()) append("\n").append(p)
        }
        body.text = BugLog.tail(120)
        // 用户往上翻日志时不要每 700ms 把他拽回底部
        if (!scroll.canScrollVertically(1)) {
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun chip(text: String, primary: Boolean): TextView = TextView(act).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 12f
        setTextColor(if (primary) 0xFFFFFFFF.toInt() else 0xFFD7DCE1.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(9f).toFloat()
            setColor(if (primary) 0xFF2E6B4F.toInt() else 0xFF2C3136.toInt())
            setStroke(dp(1f), if (primary) 0xFF3E8E68.toInt() else 0xFF454C53.toInt())
        }
        isClickable = true
    }
}
