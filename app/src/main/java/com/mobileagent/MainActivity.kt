package com.mobileagent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.agent.LookScreenHandoff
import com.mobileagent.agent.RunRegistry
import com.mobileagent.agent.ShareHandoff
import com.mobileagent.agent.ShortcutEntry
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.ui.nav.AppNav
import com.mobileagent.ui.nav.PendingChatNavigation
import com.mobileagent.ui.nav.PendingTasksNavigation
import com.mobileagent.ui.theme.MobileAgentTheme
import com.mobileagent.util.AgentNotifications
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var runRegistry: RunRegistry
    @Inject lateinit var conversations: ConversationRepository
    @Inject lateinit var shareHandoff: ShareHandoff
    @Inject lateinit var legalRepository: com.mobileagent.data.legal.LegalRepository
    @Inject lateinit var overlayController: com.mobileagent.service.OverlayController
    /** 会员/权益：启动即预取，减少"快速新建话题时档位还显示未解锁"的窗口。 */
    @Inject lateinit var entitlements: com.mobileagent.data.repo.EntitlementRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 启动即预拉云端协议（用户要求：不要等点开才拉；失败静默，页面打开时会再用缓存/兜底）
        lifecycleScope.launch {
            runCatching { legalRepository.prefetch() }
        }
        // 启动即预取会员/权益（有本地缓存则先读缓存、这里只做后台刷新；失败静默）。
        lifecycleScope.launch {
            runCatching { entitlements.refresh() }
            runCatching { entitlements.refreshMembership() }
        }
        setContent {
            // 外观：跟随系统明暗 + 用户选的主题色 / AMOLED 真黑（即改即生效）
            val appSettings by settings.settings.collectAsStateWithLifecycle(
                initialValue = com.mobileagent.data.settings.AppSettings(),
            )
            MobileAgentTheme(
                themeId = appSettings.themeId,
                amoled = appSettings.amoled,
                themeMode = appSettings.themeMode,
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppNav()
                }
            }
        }
        // 启动时的 Intent 处理（F1-7 的调试/快捷方式信任边界见各方法注释）
        openConversationFrom(intent)
        handleShareIntent(intent)
        handleShortcutIntent(intent)
        handleOverlayDebugIntent(intent)
    }

    private var shortcutsRegistered = false

    override fun onResume() {
        super.onResume()
        // F1-7：注册带本机 token 的动态快捷方式（覆盖静态 XML 的同 id 快捷方式，见方法注释）。
        // 放在 onResume 而不是 onCreate：系统对「后台发布快捷方式」有频率限制，前台注册成功率最高。
        if (!shortcutsRegistered) {
            shortcutsRegistered = true
            registerSignedShortcuts()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openConversationFrom(intent)
        handleShareIntent(intent)
        handleShortcutIntent(intent)
        handleOverlayDebugIntent(intent)
    }

    /** 真机视觉验证：debug 包才能用 adb 启动时带 `--es kai_debug_overlay "文字"` 强制显示浮层 30 秒。 */
    private fun handleOverlayDebugIntent(intent: Intent?) {
        // F1-7（2026-11-04）：这是外部可伪造的调试 extra，正式包（R8 release）一律忽略，
        // 否则任何 App 都能往用户屏幕上画一条伪装成 KAI 的浮层。
        if (!BuildConfig.DEBUG) {
            intent?.removeExtra(EXTRA_OVERLAY_DEBUG)
            return
        }
        val text = intent?.getStringExtra(EXTRA_OVERLAY_DEBUG) ?: return
        intent.removeExtra(EXTRA_OVERLAY_DEBUG)
        runCatching {
            if (text == "demo") overlayController.showDebugDemo(30) else overlayController.showForDebug(text, seconds = 30)
        }
    }

    /**
     * 桌面长按快捷方式：新对话 / 语音提问 / 任务看板。
     *
     * F1-7（2026-11-04）信任边界：MainActivity 是 exported 的（LAUNCHER / PROCESS_TEXT / SEND），
     * 任意已安装 App 都能显式发 Intent 并塞同样的 extras。因此：
     * - **语音提问**（会替用户开麦克风）只接受**内部签发**的 Intent：静态 shortcuts XML 无法携带
     *   本机随机 token，所以 [registerSignedShortcuts] 注册了同 id 的动态快捷方式覆盖它；
     *   未签名的 voice（旧静态快捷方式 / 伪造）降级为普通「新对话」，绝不开麦克风。
     * - **看屏幕**只认 [LookScreenHandoff] 里真的有截图——那是 LookScreenActivity（本身有
     *   「是否为系统数字助手」闸门）在启动本页之前写入的进程内证据，外部伪造的 Intent 没有。
     * - **新对话 / 任务看板**只影响界面（不录音、不抓屏、不执行任何操作），保持可用。
     */
    private fun handleShortcutIntent(intent: Intent?) {
        if (intent == null) return
        val shortcut = intent.getStringExtra(EXTRA_SHORTCUT) ?: return
        val signed = isInternalSigned(this, intent)
        intent.removeExtra(EXTRA_SHORTCUT)
        intent.removeExtra(EXTRA_INTERNAL_TOKEN)
        when (shortcut) {
            "voice" -> {
                if (!signed) {
                    // 可被外部伪造：不允许替用户开麦克风，降级成"只打开新对话"
                    openNewConversation()
                    return
                }
                ShortcutEntry.requestVoice()
                openNewConversation()
            }
            "look_screen" -> {
                // 只认真实截图交接。take() + set() 只做"存在性确认"，不消费内容 ——
                // 截图仍留给 ChatViewModel 在会话切换时 take() 取走并发出去。
                val shot = LookScreenHandoff.take() ?: return
                LookScreenHandoff.set(shot)
                openNewConversation()
            }
            "new_chat" -> openNewConversation()
            "tasks" -> PendingTasksNavigation.request()
        }
    }

    /** 新建话题并导航到聊天页（原 handleShortcutIntent 内联逻辑，抽出来给多个入口复用）。 */
    private fun openNewConversation() {
        lifecycleScope.launch {
            val id = conversations.createConversation()
            settings.setActiveConversation(id)
            PendingChatNavigation.request(id)
        }
    }

    /**
     * 系统入口：别的 App 里**选中文字点「KAI」**（ACTION_PROCESS_TEXT）或**分享文本到 KAI**
     * （ACTION_SEND）时，新建一个话题并把文字放进输入框——**不自动发送**，用户自己决定。
     *
     * 注意：这两个 action 按设计就是外部入口（用户主动分享），无法也不应该加 token；
     * 它们只把文字放进输入框，不产生任何自动执行。
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val text = when (action) {
            Intent.ACTION_PROCESS_TEXT ->
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            Intent.ACTION_SEND ->
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            else -> null
        }?.trim()
        if (text.isNullOrEmpty()) return
        // 消费掉 action/extras：Activity 重建（旋屏等）时不能重复建会话
        intent.action = null
        intent.removeExtra(Intent.EXTRA_TEXT)
        intent.removeExtra(Intent.EXTRA_PROCESS_TEXT)
        shareHandoff.offer(text)
        lifecycleScope.launch {
            val id = conversations.createConversation()
            settings.setActiveConversation(id)
            PendingChatNavigation.request(id)
        }
    }

    /**
     * 点「任务完成」通知进来 → 直接切到那个对话，并清掉它的"完成未读"蓝点。
     *
     * F1-7：该 extra 同样可被外部伪造。通知的 PendingIntent 由 `AgentNotifications` 构造，
     * 本次可改文件范围不含它（无法同步加 token），这里先做**存在性校验**兜底：
     * 伪造一个不存在的会话 id 不会把界面切进错乱状态。
     */
    private fun openConversationFrom(intent: Intent?) {
        val id = intent?.getLongExtra(AgentNotifications.EXTRA_CONVERSATION_ID, -1L) ?: -1L
        if (id <= 0) return
        intent?.removeExtra(AgentNotifications.EXTRA_CONVERSATION_ID)
        lifecycleScope.launch {
            if (conversations.getConversation(id) == null) return@launch
            settings.setActiveConversation(id)
            runRegistry.clearUnseen(id)
            AgentNotifications.cancelDone(this@MainActivity, id)
            PendingChatNavigation.request(id)
        }
    }

    /**
     * F1-7：static shortcuts XML 无法携带本机随机 token → 用**同 id 动态快捷方式**覆盖静态的
     * 「语音提问」，把签名 token 放进 Intent。这样语音入口既保留，又只有内部签发的 Intent 能开麦克风。
     *
     * 失败（部分 ROM / 启动器不支持动态快捷方式）时静默：静态快捷方式仍在，只是降级为新对话。
     */
    private fun registerSignedShortcuts() {
        runCatching {
            val intent = signInternal(
                this,
                Intent(this, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    putExtra(EXTRA_SHORTCUT, "voice")
                },
            )
            val info = ShortcutInfoCompat.Builder(this, SHORTCUT_VOICE_ID)
                .setShortLabel(getString(R.string.shortcut_voice_short))
                .setLongLabel(getString(R.string.shortcut_voice_long))
                .setIcon(IconCompat.createWithResource(this, R.drawable.ic_launcher_foreground))
                .setIntent(intent)
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(this, info)
        }
    }

    companion object {
        /** 内部 Intent 的签名 extra（F1-7）。 */
        private const val EXTRA_INTERNAL_TOKEN = "kai_internal_token"

        /** 桌面快捷方式 / 外部入口的 action extra（与 res/xml/shortcuts.xml 一致）。 */
        private const val EXTRA_SHORTCUT = "shortcut"

        /** adb 调试浮层 extra（仅 debug 包生效）。 */
        private const val EXTRA_OVERLAY_DEBUG = "kai_debug_overlay"

        /** 与 res/xml/shortcuts.xml 的 voice_ask 同 id：动态快捷方式会覆盖同名静态快捷方式。 */
        private const val SHORTCUT_VOICE_ID = "voice_ask"

        private const val PREFS_INTERNAL = "kai_internal_intents"
        private const val KEY_INTERNAL_TOKEN = "token"

        private val tokenLock = Any()

        @Volatile
        private var cachedToken: String? = null

        /**
         * 内部签发 token：首次使用时生成一次，存 **App 私有 SharedPreferences**。
         *
         * 为什么不是纯"进程内随机"：桌面快捷方式 / 通知 PendingIntent 的 Intent 会在进程
         * **已经死亡**之后才被系统投递，纯内存 token 一重启就失效、会把功能弄坏；
         * 存在 App 私有目录后其他 App 读不到，安全边界与进程内随机等价。
         */
        fun internalToken(context: Context): String {
            cachedToken?.let { return it }
            synchronized(tokenLock) {
                cachedToken?.let { return it }
                val prefs = context.applicationContext
                    .getSharedPreferences(PREFS_INTERNAL, Context.MODE_PRIVATE)
                val existing = prefs.getString(KEY_INTERNAL_TOKEN, null)?.takeIf { it.isNotBlank() }
                val token = existing ?: UUID.randomUUID().toString().replace("-", "").also {
                    prefs.edit().putString(KEY_INTERNAL_TOKEN, it).apply()
                }
                cachedToken = token
                return token
            }
        }

        /** 内部构造 Intent 时调用：打上签名；MainActivity 只对**签名过**的敏感 extra 生效。 */
        fun signInternal(context: Context, intent: Intent): Intent =
            intent.putExtra(EXTRA_INTERNAL_TOKEN, internalToken(context))

        private fun isInternalSigned(context: Context, intent: Intent?): Boolean =
            intent?.getStringExtra(EXTRA_INTERNAL_TOKEN) == internalToken(context)
    }
}
