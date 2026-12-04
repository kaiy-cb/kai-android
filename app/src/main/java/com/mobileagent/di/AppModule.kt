package com.mobileagent.di

import android.content.Context
import androidx.room.Room
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.ConversationDao
import com.mobileagent.data.db.McpServerDao
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SkillDao
import com.mobileagent.agent.workspace.ShellWorkspaceCommandRunner
import com.mobileagent.agent.workspace.WorkspaceChangeTracker
import com.mobileagent.data.repo.ConversationModelKey
import com.mobileagent.data.repo.DefaultAgentLevelProvider
import com.mobileagent.data.repo.DefaultModelKeyProvider
import com.mobileagent.data.sessionlog.SessionEventLog
import com.mobileagent.data.sessionlog.SessionEventRecorder
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.execution.ShellExecutor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.Cache
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * TodoStore 单例（2026-11-19）：RunCoordinator（事件写入）与 AgentLoop（尾部快照读取）
     * 必须共享同一实例——之前 RunCoordinator 自建，AgentLoop 拿不到进行中的 todo，
     * 长任务历史被裁后模型连"清单做到哪了"都丢（防遗忘补齐）。
     */
    @Provides
    @Singleton
    fun provideTodoStore(@ApplicationContext context: Context): com.mobileagent.agent.TodoStore =
        com.mobileagent.agent.TodoStore(java.io.File(context.filesDir, "todos"))

    @Provides
    @Singleton
    fun provideOkHttpClient(@ApplicationContext context: Context): OkHttpClient = OkHttpClient.Builder()
        // 审计 SEC-06：连接前用实际解析结果做 SSRF 校验（DNS rebinding 防护）。
        // UrlGuard.validate 在工具入口校验过公网地址；这里再对"已登记为必须公网"的主机
        // 复核真正拿到连接的 IP，解析失败直接拒绝（历史行为是放行）。
        // 约定：网络模块的 OkHttpClient 必须经过这层校验——直接 newBuilder() 的派生 client
        // 会继承同一个 Dns（OkHttp newBuilder 复制配置），所以全局收口只需这一处。
        .dns(com.mobileagent.util.GuardedDns())
        // P0-2（2026-11-01）：静态 X-KAI-App-Signature 头已下线。
        // 证书哈希是公开常量、与请求无绑定；现在的信任链是
        // “账号登录 → 服务端签发设备密钥（strict_device.pb.js）→ 每请求 HMAC”。
        // 这里不再附加任何静态签名头。
        .connectTimeout(20, TimeUnit.SECONDS)
        // 2026-10-19 审计：300s 读超时 + 看门狗 2 次重试 = 单轮模型请求可能挂 15 分钟
        // （真机 t3 下载任务在 model 请求阶段卡了 15min+）。压到 120s，配合 watchdog 让失败尽快可见。
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // HTTP 缓存：OkHttp 自带、默认关闭，打开后重复抓同一页不再重复下载。
        // 只缓存 GET/HEAD（POST 不缓存），所以对话/推理请求不受影响；
        // download_file 那种一次性大文件在工具侧显式走 FORCE_NETWORK，不占缓存。
        .cache(Cache(File(context.cacheDir, "http_cache"), 20L * 1024 * 1024))
        // 自建后端地址校验（见 KaiEndpointGuard）：只拦 KAI 后端接口，BYOK 的模型供应商地址不受影响。
        // 未配置后端时这里会产生一个空的 CertificatePinner，并在请求前立即失败。
        .certificatePinner(com.mobileagent.security.KaiEndpointGuard.pinner())
        .addInterceptor(com.mobileagent.security.KaiEndpointGuard.interceptor)
        .build()

    /**
     * 新话题的默认模型：取当前全局设置里的 `providerId::modelId`。
     * ConversationRepository 在建会话时调用它，保证所有创建入口行为一致。
     */
    @Provides
    @Singleton
    fun provideDefaultModelKeyProvider(settings: SettingsRepository): DefaultModelKeyProvider =
        DefaultModelKeyProvider {
            val s = settings.settings.first()
            ConversationModelKey.format(s.providerId, s.model)
        }

    /** 新话题的默认执行深度：创建那一刻的全局默认（之后该话题自己记住，改别的不会带跑它）。 */
    @Provides
    @Singleton
    fun provideDefaultAgentLevelProvider(settings: SettingsRepository): DefaultAgentLevelProvider =
        DefaultAgentLevelProvider { settings.settings.first().agentLevel.id }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AgentDatabase =
        Room.databaseBuilder(context, AgentDatabase::class.java, "mobileagent.db")
            .addMigrations(
                AgentDatabase.MIGRATION_1_2,
                AgentDatabase.MIGRATION_2_3,
                AgentDatabase.MIGRATION_3_4,
                AgentDatabase.MIGRATION_4_5,
                AgentDatabase.MIGRATION_5_6,
                AgentDatabase.MIGRATION_6_7,
                AgentDatabase.MIGRATION_7_8,
                AgentDatabase.MIGRATION_8_9,
            )
            .build()

    /**
     * 会话事件日志（只追加旁路；移植自 DSH session log 设计，MIT）。
     *
     * 当前**只写不读**：Room 消息表仍是 UI 与上下文的唯一读模型，日志用于后续
     * 「派生历史 / 崩溃恢复 / 格式迁移」。写入失败不影响主流程（见 SessionEventRecorder）。
     */
    @Provides
    @Singleton
    fun provideSessionEventRecorder(
        @ApplicationContext context: Context,
        json: Json,
    ): SessionEventRecorder = SessionEventRecorder(
        SessionEventLog(File(context.filesDir, "session-events"), json = json),
    )

    /**
     * 工作区变更追踪（移植自 DSH `workspace-changes`，MIT）：轮开始记基线、轮结束出摘要。
     * git 工作区走 git；**非 git（如真机手机）走 RunCheckpointStore 的写前备份回退**。
     */
    @Provides
    @Singleton
    fun provideWorkspaceChangeTracker(
        shell: ShellExecutor,
        @ApplicationContext context: Context,
    ): WorkspaceChangeTracker = WorkspaceChangeTracker(
        runner = ShellWorkspaceCommandRunner(shell),
        checkpointSource = com.mobileagent.checkpoint.RunCheckpointWorkspaceSource(context),
    )

    /**
     * 团队共享任务板/信箱（移植自 DSH `agent-team`，MIT）：按会话持久化到
     * `files/team-board/team-<conversationId>.jsonl`（只追加、可回放），跨子代理共享。
     */
    @Provides
    @Singleton
    fun provideTeamTaskBoard(
        @ApplicationContext context: Context,
    ): com.mobileagent.agent.team.TeamTaskBoard =
        com.mobileagent.agent.team.TeamTaskBoard(File(context.filesDir, "team-board"))

    @Provides
    fun provideConversationDao(db: AgentDatabase): ConversationDao = db.conversationDao()

    @Provides
    fun provideMessageDao(db: AgentDatabase): MessageDao = db.messageDao()

    @Provides
    fun provideSkillDao(db: AgentDatabase): SkillDao = db.skillDao()

    @Provides
    fun provideMcpServerDao(db: AgentDatabase): McpServerDao = db.mcpServerDao()
}
