package com.mobileagent

import android.app.Application
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.repo.KaiAccountRepository
import com.mobileagent.data.repo.SkillRepository
import com.mobileagent.data.settings.SettingsRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppStartupEntryPoint {
    fun skillRepository(): SkillRepository
    fun mcpRepository(): com.mobileagent.mcp.McpRepository
    fun conversationRepository(): ConversationRepository
    fun settingsRepository(): SettingsRepository
    /** 定时任务（P2-11）：启动时重排闹钟（AlarmManager 不跨进程重启存活）。 */
    fun scheduleManager(): com.mobileagent.service.ScheduleManager
    /** 执行浮层 v2（"灵动岛"）：启动观察器（有任务在跑、KAI 不在前台且开启时显示）。 */
    fun overlayController(): com.mobileagent.service.OverlayController
    /** 云同步（三期）：启动"变化即同步"监视（用户要求自动同步，不用手动点）。 */
    fun cloudSyncRepository(): com.mobileagent.data.repo.CloudSyncRepository
    fun gateNotificationController(): com.mobileagent.util.GateNotificationController
    /** 账号仓库：冷启动上报在线状态/启动次数（管理台统计）。 */
    fun accountRepository(): KaiAccountRepository
    /** 云端业务文案包（防拆包）：冷启动尽早实例化 → 读本地缓存 + 后台静默刷新。 */
    fun guidePackRepository(): com.mobileagent.guides.GuidePackRepository
}

@HiltAndroidApp
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        // 崩溃记录：**放在最前面**。启动路径上的崩溃（比如上次那个"一打开就闪退"）
        // 必须能被记下来，否则 release 包一出问题就只能靠用户复述现象。
        runCatching { com.mobileagent.util.CrashReporter.install(this) }
        // 后台进程收尾：清掉上一个 KAI 进程留下的 root 孤儿（App 被强杀时来不及收尾）
        runCatching { com.mobileagent.execution.BackgroundCleanup.cleanupStale() }
        // 前台/后台判定：任务完成时决定弹应用内横幅还是推系统通知
        com.mobileagent.util.AppForeground.install(this)
        // 2026-10-30：记录当前前台 Activity。浏览器截图改用 PixelCopy，需要宿主 Window；
        // 而 WebView 是用 Application context 创建的单例，从 view.context 反查不到 Activity。
        runCatching {
            registerActivityLifecycleCallbacks(
                object : android.app.Application.ActivityLifecycleCallbacks {
                    override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
                    override fun onActivityStarted(activity: android.app.Activity) {}
                    override fun onActivityResumed(activity: android.app.Activity) {
                        com.mobileagent.browser.BrowserSession.setHostActivity(activity)
                    }
                    override fun onActivityPaused(activity: android.app.Activity) {}
                    override fun onActivityStopped(activity: android.app.Activity) {}
                    override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
                    override fun onActivityDestroyed(activity: android.app.Activity) {
                        com.mobileagent.browser.BrowserSession.clearHostActivity(activity)
                    }
                },
            )
        }
        val entry = EntryPointAccessors.fromApplication(this, AppStartupEntryPoint::class.java)
        // 云端业务文案包（防拆包）：尽早实例化——同步读本地缓存（毫秒级），网络刷新完全异步；
        // 未登录/无网时静默失败，各业务点自动用中性兜底（详见 docs/GUIDE-CLOUD-MIGRATION.md）。
        runCatching { entry.guidePackRepository() }
        // 在线状态 / 启动次数：每次进程冷启动上报一次（未登录时静默跳过）。
        // 在线状态本身由 60 秒心跳（/api/kai/me）刷新，这里只负责启动计数。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { entry.accountRepository().reportLaunchInBackground() }
        }
        // P0 原生崩溃（2026-10-30）：App 的 CrashReporter 只接 Java 异常，而线上反复出现的
        // 闪退是 ART 解释器 + JIT/OSR 的 SIGSEGV（native 崩溃，完全不进 uncaughtExceptionHandler）。
        // 这里启动时在后台线程读一次系统的 dropbox（root 通道；节流 6 小时一次），解析成
        // files/crash-native/*.json；已登录时顺带把未上报的补报云端。全程静默：
        // 无 root / su 超时 / 服务端未部署集合都不影响启动、不弹任何提示。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { com.mobileagent.util.NativeCrashCollector.collect(this@App) }
            runCatching {
                com.mobileagent.util.NativeCrashUploader.uploadPending(
                    this@App,
                    entry.accountRepository(),
                )
            }
        }
        // Approval/question reminders belong to the application, not one chat screen.
        entry.gateNotificationController().start()
        // 定时任务（P2-11）：闹钟不跨进程死亡存活，所以每次进程启动都把 schedules.txt 重排一遍
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { entry.scheduleManager().reschedule() }
        }
        // 执行浮层 v2（"灵动岛"）：开始观察运行状态（是否显示由开关 + 悬浮窗权限 + 前台状态共同决定）
        runCatching { entry.overlayController().start() }
        // 云同步监视（三期）：本地内容一变，十几秒内自动上传（没有开启任何云同步开关时它只做长等待）
        val cloudScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        runCatching { entry.cloudSyncRepository().startAutoWatch(cloudScope) }
        // MCP 自动补同步**单独一个协程**：不跟技能/迁移那些步骤共用 try，
        // 前面任何一步失败都不会把它一起跳过（真实踩过：放在大 runCatching 里被静默跳过）。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                val mcp = entry.mcpRepository()
                mcp.syncFromDisk()
                mcp.autoSyncStale()
            }
        }
        // F1-4 收尾（2026-11-04）：老数据迁移——手动上下文窗口从「全局单值」搬到
        // 「当前供应商档案」，之后切供应商不再被上一家的窗口带跑（长会话"像从零开始"的根因之一）。
        // 独立协程：不和技能/迁移那些步骤共用 try（前面任何一步失败都不能把它跳过）；
        // 幂等（迁移后全局=0 直接跳过）；失败静默，不阻塞启动。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { entry.settingsRepository().migrateContextWindowToProfiles() }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                // 技能以文件夹（skills/<名字>/SKILL.md）为准：扫盘入库。
                // 内置技能内容**不再随 APK 分发**（防拆包，用户要求）——登录后由
                // ContentSyncRepository 从服务器下发；老用户已装的在磁盘上原样可用。
                val skills = entry.skillRepository()
                skills.syncFromDisk()
                // MCP 同步不在这里做：上面那个独立协程已经 syncFromDisk + autoSyncStale，
                // 两处并发扫同一批文件盘是重复 IO（启动时白扫两遍）。
                // 工具箱整理：一个工具一个文件夹（散在 bin/ 根目录的旧文件收进各自的文件夹，
                // 脚本里写死的旧路径会被同步改写，见 Toolbox.migrateFlatFiles）
                runCatching { com.mobileagent.tools.Toolbox.migrateFlatFiles(com.mobileagent.tools.Toolbox.root(this@App)) }
                val settings = entry.settingsRepository()
                val conversations = entry.conversationRepository()
                // 话题级模型：老版本升级上来的会话没有记录 → 用当前全局默认补齐，
                // 否则之后在别的话题换模型、再切回来会把旧话题的模型带跑（用户反馈的 bug）。
                runCatching {
                    val st = settings.settings.first()
                    conversations.backfillModelOverrides(
                        com.mobileagent.data.repo.ConversationModelKey.format(st.providerId, st.model),
                    )
                }
                val active = settings.activeConversationId.first()
                val id = conversations.ensureConversation(active)
                if (active != id) settings.setActiveConversation(id)
            }
        }
    }
}
