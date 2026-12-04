package com.mobileagent

import com.mobileagent.agent.AgentLoop
import com.mobileagent.agent.ContextCompactor
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.repo.SkillRepository
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.ModelListClient
import com.mobileagent.mcp.McpRepository
import com.mobileagent.tools.ToolRegistry
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 供 debug 工具（DebugRunner）在非 Activity 环境访问 Hilt 单例。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface DebugEntryPoint {
    fun settingsRepository(): SettingsRepository
    fun conversationRepository(): ConversationRepository
    fun skillRepository(): SkillRepository
    fun mcpRepository(): McpRepository
    fun modelListClient(): ModelListClient
    fun contextCompactor(): ContextCompactor
    fun agentLoop(): AgentLoop
    fun toolRegistry(): ToolRegistry
    fun deviceUi(): com.mobileagent.execution.DeviceUi
    fun rootDevice(): com.mobileagent.execution.RootDevice
    fun experienceStore(): com.mobileagent.experience.ExperienceStore
    fun rememberPreferenceTool(): com.mobileagent.experience.RememberPreferenceTool
    /** 成本统计验证（P0-5）：直接查消息表的用量聚合。 */
    fun appDatabase(): com.mobileagent.data.db.AgentDatabase
    /** 直接拿单个工具（按名字），用于真机验证工具本身而不是整条 Agent 链路。 */
    fun toolRegistryForDebug(): ToolRegistry
    /** 排队消息恢复验证（P1-9）：读内存队列状态。 */
    fun runCoordinator(): com.mobileagent.agent.RunCoordinator
    /** 定时任务（P2-11）：排程/取消/查看。 */
    fun scheduleManager(): com.mobileagent.service.ScheduleManager
    /** 快捷路径（P2-12）：清单与注入文本验证。 */
    fun shortcutStore(): com.mobileagent.experience.ShortcutStore
    /** 执行浮层 v2（"灵动岛"）：窗口/权限/文本状态验证。 */
    fun overlayController(): com.mobileagent.service.OverlayController
    /** ShellExecutor：shellprobe 调试入口（跑任意命令并落盘输出，验证 PATH/Termux/Shizuku 通道）。 */
    fun shellExecutor(): com.mobileagent.execution.ShellExecutor
    /** 内置 Linux 环境安装器：linux_install / linux_probe / linux_rm 调试入口。 */
    fun linuxEnvInstaller(): com.mobileagent.execution.LinuxEnvInstaller
    /** KAI 账号：auth_state / auth_login / auth_register / auth_logout 调试入口。 */
    fun kaiAccountRepository(): com.mobileagent.data.repo.KaiAccountRepository
    /** 云端内容同步（技能包/提示词/预设）：content_probe 调试入口。 */
    fun contentSyncRepository(): com.mobileagent.data.repo.ContentSyncRepository
    /** 用户数据云同步（三期）：cloud_probe 调试入口。 */
    fun cloudSyncRepository(): com.mobileagent.data.repo.CloudSyncRepository
    /** 连续语音验证：voice_inject 注入"已识别"文本，走真实下游链路。 */
    fun voiceInputController(): com.mobileagent.voice.VoiceInputController
}
