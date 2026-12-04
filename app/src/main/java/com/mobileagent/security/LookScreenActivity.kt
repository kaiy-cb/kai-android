package com.mobileagent.security

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.mobileagent.MainActivity
import com.mobileagent.agent.LookScreenHandoff
import com.mobileagent.execution.DeviceUi
import com.mobileagent.tools.ui.Screenshots
import dagger.hilt.android.AndroidEntryPoint
import java.io.FileOutputStream
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「看屏幕」透明捕获页（系统数字助手入口 ACTION_ASSIST）。
 *
 * 工作方式：用户把 KAI 设为默认助手后，在任意 App 里唤起助手 → 系统把本 Activity
 * 以**透明主题**启动在原界面之上 → 我们立刻截屏（此时背后仍是用户看到的 App）→
 * 把截图交给聊天页 → 新建会话并自动提问"这是什么界面"。
 *
 * 约束（写清楚，不画饼）：
 * - 必须被系统选为数字助手；国产 ROM 可能不允许第三方接管（那就用划词/分享入口）；
 * - Activity 必须透明且尽快 finish，不能把 KAI 界面盖在原 App 上；
 * - 截图能力沿用现有通道（无障碍优先 / root 兜底）；两个通道都没有时明确失败。
 */
@AndroidEntryPoint
class LookScreenActivity : ComponentActivity() {

    @Inject lateinit var deviceUi: DeviceUi

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 安全闸门（审计 P1-6）：本 Activity 是 exported 的 ASSIST 入口，任意已安装 App
        // 都能显式拉起它 → 会把用户当前屏幕截下来发给云端模型。只有"KAI 确实是系统
        // 默认数字助手"时才允许继续；否则直接退出、不留任何截图。
        if (!isDefaultAssistant()) {
            android.widget.Toast.makeText(
                this,
                "请先在系统设置里把 KAI 设为数字助手，再使用「看屏幕」",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            finish()
            return
        }
        lifecycleScope.launch {
            val shot = withContext(Dispatchers.IO) { capture() }
            if (shot != null) LookScreenHandoff.set(shot)
            // 交给主界面：新建会话 + 打开聊天；聊天页取走截图并自动提问
            runCatching {
                startActivity(
                    Intent(this@LookScreenActivity, MainActivity::class.java)
                        .putExtra("shortcut", "look_screen")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            finish()
        }
    }

    /**
     * 系统设置里登记的默认助手是否就是本页。
     *
     * 只看 `assistant`（系统数字助手）与 `voice_interaction_service`（语音助手）；
     * 两者都不指向本组件 = 调用者不是系统、而是别的 App 显式启动 → 拒绝。
     */
    private fun isDefaultAssistant(): Boolean {
        val expected = ComponentName(this, LookScreenActivity::class.java)
        for (key in listOf("assistant", "voice_interaction_service")) {
            val raw = runCatching {
                android.provider.Settings.Secure.getString(contentResolver, key)
            }.getOrNull() ?: continue
            val comp = ComponentName.unflattenFromString(raw) ?: continue
            if (comp.packageName == packageName &&
                comp.className.equals(expected.className, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun capture(): String? = runCatching {
        val bitmap = kotlinx.coroutines.runBlocking { deviceUi.screenshot() } ?: return@runCatching null
        val file = Screenshots.nextFile(this)
        FileOutputStream(file).use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        }
        val w = bitmap.width
        val h = bitmap.height
        bitmap.recycle()
        if (w <= 0 || h <= 0) null else file.absolutePath
    }.getOrNull()
}
