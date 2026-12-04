package com.mobileagent.input

import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.delay

/**
 * 只干一件事的输入法：把 Agent 要输入的文本「提交」进当前输入框。
 *
 * 为什么需要它：**有 root 也不等于能输入中文**。
 * `input text` 走的是 KeyCharacterMap，只能打 ASCII —— 中文会直接抛
 * `NullPointerException: Attempt to get length of null array`（真机实测）。
 * 剪贴板路子也不行：`cmd clipboard` 在 Android 15 上已经没有实现。
 *
 * 所以在 root 通道里我们用「临时切换到自己这个输入法」的方式输入任意文本（含中文/emoji）：
 * 1. root 执行 `ime enable` + `ime set` 把默认输入法换成它（无需用户点任何东西）；
 * 2. 系统绑定本输入法时会回调 [onStartInput]，我们在那里把待输入文本 commit 进去；
 * 3. 输入完成立刻把默认输入法切回用户原来的那个。
 *
 * 它**不画键盘**（onCreateInputView 返回 null），所以不会挡住屏幕；
 * 平时也不在任何输入法列表里被选中，用户完全感知不到。
 */
class AgentImeService : InputMethodService() {

    override fun onCreateInputView(): View? = null

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        AgentIme.commitPending(this)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        AgentIme.commitPending(this)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        AgentIme.commitPending(this)
    }
}

/** Agent 与 [AgentImeService] 之间的同进程握手（同一个 App 进程，用静态字段即可）。 */
object AgentIme {

    /**
     * 在系统里注册的组件名：`ime enable` / `ime set` 用的是这个字符串。
     * 必须跟着 applicationId 走（包名换了这里也得换），所以从 BuildConfig 推。
     */
    val COMPONENT: String = com.mobileagent.BuildConfig.APPLICATION_ID + "/com.mobileagent.input.AgentImeService"

    private val lock = Any()

    @Volatile
    private var pending: String? = null

    @Volatile
    private var committed: String? = null

    /** 登记待输入文本（必须在切换输入法之前调用）。 */
    fun prepare(text: String) {
        synchronized(lock) {
            pending = text
            committed = null
        }
    }

    /** 输入法拿到输入连接后调用：把待输入文本写进去。 */
    fun commitPending(ime: InputMethodService): Boolean {
        val text = synchronized(lock) { pending } ?: return false
        val connection = ime.currentInputConnection ?: return false
        val ok = try {
            connection.commitText(text, 1)
        } catch (t: Throwable) {
            false
        }
        if (ok) {
            synchronized(lock) {
                committed = text
                pending = null
            }
        }
        return ok
    }

    /** 等待文本真的提交成功（最多 [timeoutMs]）。 */
    suspend fun awaitCommit(timeoutMs: Long = 2500): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (committed != null) return true
            delay(80)
        }
        return committed != null
    }

    /** 收尾：清掉状态，避免下一次误提交上一轮的文本。 */
    fun reset() {
        synchronized(lock) {
            pending = null
            committed = null
        }
    }
}
