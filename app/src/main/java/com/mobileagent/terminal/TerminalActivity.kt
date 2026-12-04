package com.mobileagent.terminal

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 终端界面（对标 AiCode 的终端页 / Eta 的 PTY 控制台）。
 *
 * 用户在这里能看到 Agent 正在跑的持久会话，也可以**直接接管**输入命令、
 * Ctrl-C 中断、Tab 补全、上下方向键（发送原始控制字符到同一进程）。
 *
 * 轮询设计：会话输出由 TerminalSessions 的后台线程维护，界面每 400ms 拉一次缓冲，
 * 比自己维护一套监听回调更简单、也不会因为 Activity 重建丢数据。
 */
class TerminalActivity : Activity() {

    companion object {
        const val EXTRA_SESSION_ID = "extra_session_id"
    }

    private lateinit var output: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var status: TextView
    private var sessionId: Long = -1L

    private val handler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionId = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
        if (sessionId <= 0) sessionId = TerminalSessions.list().lastOrNull()?.id ?: -1L

        val rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1020"))
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 8, 12, 8)
        }
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#9BE7FF"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        toolbar.addView(status)
        toolbar.addView(navButton("新建") { openNewSession() })
        toolbar.addView(navButton("关闭") { closeCurrent() })
        toolbar.addView(navButton("返回") { finish() })

        output = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(20, 12, 20, 12)
        }
        scroll = ScrollView(this).apply {
            addView(output)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }

        input = EditText(this).apply {
            hint = "输入命令后回车（可长按选择）"
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#667085"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, actionId, event ->
                val enter = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                    event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER
                if (enter) {
                    sendLine()
                    true
                } else {
                    false
                }
            }
        }
        val sendBtn = navButton("发送") { sendLine() }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 8, 12, 8)
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sendBtn)
        }

        val keysRow = HorizontalScrollView(this).apply {
            addView(
                LinearLayout(this@TerminalActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(10, 4, 10, 12)
                    addView(navButton("Ctrl-C") { raw("\u0003") })
                    addView(navButton("Tab") { raw("\t") })
                    addView(navButton("↑") { raw("\u001B[A") })
                    addView(navButton("↓") { raw("\u001B[B") })
                    addView(navButton("←") { raw("\u001B[D") })
                    addView(navButton("→") { raw("\u001B[C") })
                    addView(navButton("clear") { input.text.clear() })
                },
            )
        }

        rootView.addView(toolbar)
        rootView.addView(scroll)
        rootView.addView(keysRow)
        rootView.addView(inputRow)
        setContentView(rootView)
    }

    private fun navButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTextColor(Color.parseColor("#93C5FD"))
        setPadding(22, 10, 22, 10)
        setOnClickListener { onClick() }
    }

    private fun openNewSession() {
        Thread {
            val session = runCatching {
                kotlinx.coroutines.runBlocking {
                    TerminalSessions.create(applicationContext, null, preferRoot = true)
                }
            }.getOrNull()
            handler.post {
                if (session != null) {
                    sessionId = session.id
                    refresh()
                } else {
                    status.text = "无法创建终端会话"
                }
            }
        }.start()
    }

    private fun closeCurrent() {
        if (sessionId > 0) TerminalSessions.close(sessionId)
        val next = TerminalSessions.list().lastOrNull()?.id
        if (next == null) {
            finish()
        } else {
            sessionId = next
            refresh()
        }
    }

    private fun sendLine() {
        val text = input.text?.toString().orEmpty()
        if (text.isEmpty()) return
        if (sessionId <= 0) {
            status.text = "还没有终端会话，先点「新建」"
            return
        }
        TerminalSessions.writeRaw(sessionId, text + "\n")
        input.text.clear()
    }

    private fun raw(text: String) {
        if (sessionId > 0) TerminalSessions.writeRaw(sessionId, text)
    }

    private fun refresh() {
        val session = TerminalSessions.get(sessionId)
        if (session == null) {
            val latest = TerminalSessions.list().lastOrNull()
            if (latest == null) {
                status.text = "没有会话（点「新建」开一个）"
                output.text = ""
                return
            }
            sessionId = latest.id
            return
        }
        status.text = session.name + (if (session.root) " · root" else " · 普通") +
            (if (session.alive) "" else " · 已退出") + " · " + session.cwd.orEmpty().substringAfterLast('/')
        val raw = session.buffer()
        // 内部完成标记（__KAI_DONE_xxx__0）是协议用的，不给用户看
        val text = raw.lines()
            .filterNot { it.startsWith("__KAI_DONE_") }
            .joinToString("\n")
        if (output.text.toString() != text) {
            val atBottom = scroll.getChildAt(0)?.height?.let { it - scroll.height - scroll.scrollY <= 8 } ?: true
            output.text = if (text.length > 40_000) text.takeLast(40_000) else text
            if (atBottom) {
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(pollRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
