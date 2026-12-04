package com.mobileagent.data.repo

import android.content.Context
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.mcp.McpPresets
import com.mobileagent.mcp.McpRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 用户数据云同步（三期，用户要求：**默认关、打开才上传**）。
 *
 * 覆盖四类（设置页四个开关，缺省全关）：
 * - 技能：**用户自己装的**（builtin=false）——内置技能走内容分发（ContentSyncRepository），不在此列；
 * - MCP 配置：mcp/<名字>/server.json（**可能含第三方服务密钥——UI 必须提醒**）；
 * - 记忆/经验：experience/ 与 notes/ 目录下的 .md 文件（两个服务端 kind，一个开关）；
 * - 对话：加密传输到账号云端（换机/重装后可恢复；本机删掉的会话不会被云端倒灌）。
 *
 * 算法（对齐 APP-CONTRACT）：
 * 1) 全量 pull → 云端更新落本地；云端墓碑 → 删本地（**仅当我们同步过它**，否则不碰）；
 * 2) 本地改动 → push（带上次记下的 rev）；本地删除 → 上传墓碑；
 * 3) 双向都改 → **都不丢**：云端为准写主名，本地版本另存「冲突副本」并按新条目推送；
 * 4) 每个条目记 (rev, 内容哈希)；哈希口径按 kind 归一化，换设备/换格式不误判。
 *
 * 纪律：全程静默失败（本地数据绝不被网络问题波及）；开关关闭时连读都不做。
 */
@Singleton
class CloudSyncRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: KaiAccountClient,
    private val accountRepo: KaiAccountRepository,
    private val settings: SettingsRepository,
    private val skills: SkillRepository,
    private val mcpStore: McpStore,
    private val mcpRepository: McpRepository,
    private val conversations: ConversationRepository,
    /**
     * 只给自动同步触发层用：订阅"消息表变了"的轻量信号（MessageDao.observeChangeTicks）。
     * 同步协议本身一行不动，也不为这一个监听去改上层仓库的接口。
     */
    private val db: AgentDatabase,
    /** 内置 MCP 预设（云端下发）：这些不算"用户数据"，同步时要排除。 */
    private val contentSync: ContentSyncRepository,
    /**
     * 商业化权益（2026-10-28）：云同步是**会员专属**（服务端 `cloud_sync` 功能点 min_plan=pro）。
     *
     * 客户端只做体验拦截（非会员不发请求、不刷日志噪音）；真正的硬锁在服务端。
     * 依赖方向：CloudSync → EntitlementRepository → KaiAccountRepository，无环。
     */
    private val entitlements: EntitlementRepository,
) {

    private val prefs = context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    data class CloudSyncStatus(
        val busy: Boolean = false,
        val summary: String = "",
        val at: Long = 0,
        val failed: Boolean = false,
    )

    private val _status = MutableStateFlow(CloudSyncStatus())
    val status: StateFlow<CloudSyncStatus> = _status

    // ---------- 会员门禁（云同步是会员专属） ----------

    /**
     * 云同步此时是否可用（本地体验判定）。
     *
     * 判定用的是**权益快照**里的 `cloud_sync` 功能点（服务端 min_plan=pro），
     * 快照过期/离线一律 false —— 与"付费能力不降级"的口径一致。
     * 真正的拦截在服务端；这里只是避免非会员反复打接口（403 风暴/日志噪音）。
     */
    fun isCloudSyncEntitled(): Boolean =
        runCatching { entitlements.check("cloud_sync").ok }.getOrDefault(false) ||
            // 2026-10-28 真机反馈：权益快照有 5 分钟 TTL，刚开通/刚升级会员时快照里可能还没
            // 下发 cloud_sync 功能点，会员会被误锁。这里以 /ent/membership 的会员态兜底；
            // 真正的放行仍在服务端（sync 路由有硬门禁），所以兜底不会"白送"。
            (entitlements.membership.value?.isMember == true)

    /** 非会员时给用户看的一句话（同时作为同步状态展示，不再是英文/HTTP 错误）。 */
    private fun cloudSyncLockedText(): String = "云同步是会员功能，开通后可用（本地数据不受影响）"

    /**
     * 会员失效时的强制收口：只要四个数据开关/自动同步有一个还开着，就全部关掉。
     * 用户 2026-11-05 明确要求；本地数据保留，只停上传与恢复入口。
     */
    private suspend fun revokeCloudSyncSwitchesIfNotEntitled(allowed: Boolean) {
        if (allowed) return
        // 只对"服务端已明确告诉我不是会员"的情况收口。离线/快照过期时 membership 可能为 null
        // 或仍是会员——那种情况不能把付费会员的开关静默关掉。
        val knownNonMember = entitlements.membership.value?.isMember == false
        if (!knownNonMember) return
        val s = settings.settings.first()
        val anyOn = s.cloudSyncSkills || s.cloudSyncMcp || s.cloudSyncMemory ||
            s.cloudSyncConversations || s.cloudSyncAuto
        if (!CloudSyncRules.shouldRevokeSwitches(allowed, anyOn)) return
        // 只有"曾经是会员（有套餐/有效期）"才说"已到期"；从未开通过的新账号不能说成到期。
        val m = entitlements.membership.value
        val everMember = (!m?.plan.isNullOrBlank() && m?.plan != "free") ||
            !m?.planExpires.isNullOrBlank()
        settings.disableAllCloudSync()
        _status.update {
            CloudSyncStatus(
                busy = false,
                summary = if (everMember) {
                    "会员已到期，已自动关闭云同步开关；本地数据保留"
                } else {
                    "云同步是会员功能，已关闭云同步开关；本地数据保留"
                },
                at = System.currentTimeMillis(),
            )
        }
        logSync("membership lost -> cloud sync switches force-disabled")
    }

    /**
     * 会员恢复后的补跑：`false → true` 才触发，避免快照每次心跳都重放一次全量同步。
     * 纯逻辑在 [CloudSyncRules.shouldRetryOnMembershipChange]（有单测）。
     */
    private suspend fun retryCloudSyncIfMembershipRestored(wasAllowed: Boolean, nowAllowed: Boolean) {
        if (!CloudSyncRules.shouldRetryOnMembershipChange(wasAllowed, nowAllowed)) return
        logSync("membership restored -> retry cloud sync")
        // 复用自动同步入口（尊重"任意开关打开 / 自动同步开 / 已登录"三道条件）；
        // force 只绕过 15 分钟防抖，不绕过用户自己的开关。
        runCatching { autoSyncIfDue(force = true) }
    }

    /** 手动同步 / 开关打开时的立即同步：不看防抖，直接跑一轮。 */
    suspend fun syncNow(): String {
        // 会员门禁（2026-10-28）：非会员一条网络请求都不发，直接给可执行文案。
        if (!isCloudSyncEntitled()) {
            val text = cloudSyncLockedText()
            _status.value = CloudSyncStatus(busy = false, summary = text, at = System.currentTimeMillis())
            logSync("sync skipped: not entitled (cloud_sync is member-only)")
            return text
        }
        if (!mutex.tryLock()) return "上一次同步还在进行"
        _status.update { it.copy(busy = true) }
        return try {
            val text = withContext(Dispatchers.IO) { runOnce() }
            _status.value = CloudSyncStatus(busy = false, summary = text, at = System.currentTimeMillis())
            text
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            val text = "同步失败：" + (t.message ?: t.javaClass.simpleName)
            // 失败冷却：避免网络/服务端抖动时自动重试把后端打爆（真机事故）
            failureBackoffUntil = System.currentTimeMillis() + FAILURE_BACKOFF_MS
            _status.value = CloudSyncStatus(busy = false, summary = text, at = System.currentTimeMillis(), failed = true)
            text
        } finally {
            _status.update { it.copy(busy = false) }
            lastRunAt = System.currentTimeMillis()
            mutex.unlock()
        }
    }

    // ---------- 自动同步（用户要求：内容一变就自动传，不用手动点） ----------

    private var watchJob: Job? = null

    @Volatile
    private var lastRunAt: Long = 0L

    /** 自动同步开关（false = 只有手动「立即同步」；启动/心跳/改动监听都不自动跑）。 */
    @Volatile
    private var autoSyncEnabled: Boolean = true

    /**
     * 同步失败后的强制冷却截止时间（0.1.73 真机事故）：
     * 服务器被大块上传拖慢时，客户端反复重试会形成正反馈，把后端 CPU/内存打满。
     * 失败后 5 分钟内不再自动触发（手动「立即同步」仍可用）。
     */
    @Volatile
    private var failureBackoffUntil: Long = 0L

    /** 自动同步监视当前看到的四个开关（设置 Flow 更新，主循环读取；跨协程所以 @Volatile）。 */
    @Volatile
    private var watchSwitches = CloudSyncTrigger.Switches()

    /**
     * 启动"变化即同步"监视（App 启动时挂在应用级作用域，进程活着期间常驻）。
     *
     * 为什么不再"每 15 秒算一次全库指纹"：那是不管有没有变化都定时扫一遍——白耗 IO/电量
     * （要列会话、每个会话 countMessages/lastMessageId、还要扫盘）。现在改成事件驱动，变化才醒：
     *  - 事件源是 **Room 的表变化 Flow**：会话/消息/技能/MCP。每个类别只在它自己的开关
     *    打开时才订阅；四个开关全关时连一条数据库查询都不发（省电，也是隐私红线）。
     *  - 事件统一交给 [CloudSyncTrigger] 判定（纯逻辑、有单测）：2 秒防抖合并连续改动；
     *    同步结束后 5 秒静默窗口挡掉"同步自己写库"的回声；自动同步最快 15 秒一轮，
     *    避免聊天/长任务期间消息不断时每条消息都打一次接口。
     *  - 没有数据库的文本类（experience/notes/shortcuts）没有变化事件可听，靠 5 分钟安全网
     *    + 现有 syncNow()/syncOnLaunch() 触发路径兜底（见 [CloudSyncTrigger.Policy]）。
     *  - 失败时保留"待处理变化"并按 60 秒节流重试，网络断了不会空转打接口。
     */
    fun startAutoWatch(scope: CoroutineScope) {
        if (watchJob?.isActive == true) return
        scope.launch {
            settings.settings.collect { autoSyncEnabled = it.cloudSyncAuto }
        }
        // 会员恢复（兑换/续费/重新登录）→ 立刻补一轮同步，不用等下一个 15 分钟窗口。
        // 同时观察 snapshot 与 membership：前者携带 cloud_sync 功能点，后者在兑换时先变。
        scope.launch {
            var wasAllowed = isCloudSyncEntitled()
            merge(
                entitlements.snapshot.map { Unit },
                entitlements.membership.map { Unit },
            ).collect {
                val allowed = isCloudSyncEntitled()
                // 2026-11-05 用户要求：会员到期/非会员时，账号数据下四个开关必须自动关掉，
                // 不能出现"已经不是会员但开关还开着"的状态。先收口，再考虑恢复重试。
                revokeCloudSyncSwitchesIfNotEntitled(allowed)
                retryCloudSyncIfMembershipRestored(wasAllowed, allowed)
                wasAllowed = allowed
            }
        }
        watchJob = scope.launch {
            // 监视自身绝不打扰用户：旧实现是"每轮 try/catch"；事件驱动的订阅是长驻的，
            // 所以把保护放外层——任何意外异常都只让监视退避重启，而不是让 App 崩或监视永久失效。
            while (isActive) {
                try {
                    watchLoop()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    delay(RESTART_DELAY_MS)
                }
            }
        }
    }

    /**
     * 事件驱动主循环：有变化才醒，没变化一直睡（最长睡到下一次该判定的时刻 / 安全网）。
     * 没有固定周期，所以"没变化时"是零数据库查询、零网络。
     */
    private suspend fun watchLoop() = coroutineScope {
        // 每次（重）启动都从"全关"开始：开关状态以设置 Flow 为准，不沿用上一次的猜测
        watchSwitches = CloudSyncTrigger.Switches()
        // CONFLATED：只关心"还有变化待处理"，连续改动自动合并（值 = 变化发生的时刻）
        val changes = Channel<Long>(Channel.CONFLATED)
        var dataJob: Job? = null

        // 设置 Flow 是 DataStore（不是数据库），常驻收集；它决定"订阅哪些表"
        val switchJob = launch {
            while (isActive) {
                try {
                    settings.settings
                        .map {
                            CloudSyncTrigger.Switches(
                                skills = it.cloudSyncSkills,
                                mcp = it.cloudSyncMcp,
                                memory = it.cloudSyncMemory,
                                conversations = it.cloudSyncConversations,
                            )
                        }
                        .distinctUntilChanged()
                        .collect { next ->
                            val prev = watchSwitches
                            watchSwitches = next
                            if (!next.any) {
                                // 四个开关全关：断开所有数据库订阅 → 零 DB 读
                                dataJob?.cancel()
                                dataJob = null
                            } else if (dataJob?.isActive != true || prev != next) {
                                // 开关/类别变了：按新开着的类别重建订阅（关着的类别不查表）
                                dataJob?.cancel()
                                dataJob = launch { publishDataChanges(next, changes) }
                            }
                        }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // DataStore 偶发 IO 异常：退避后重新收集设置，别把整个监视带走
                }
                // 正常结束（不该发生）也退避一下，避免异常状态下忙等重订阅
                delay(RESTART_DELAY_MS)
            }
        }

        var lastChangeAt = 0L
        while (isActive) {
            // 手动模式：自动监视只保活不触发（手动「立即同步」独立走 syncNow）
            if (!autoSyncEnabled) {
                delay(5_000L)
                continue
            }
            // 会员专属（2026-10-28）：非会员不进入同步循环，也不读数据库/不发请求。
            // 会员状态恢复由 startAutoWatch 的 membership 监听触发补跑；这里只做低频复查兜底。
            if (!isCloudSyncEntitled()) {
                delay(ENTITLEMENT_RECHECK_MS)
                continue
            }
            // 失败冷却期内不自动触发（手动同步绕开这里），防止重试风暴
            if (System.currentTimeMillis() < failureBackoffUntil) {
                delay(30_000L)
                continue
            }
            val decision = CloudSyncTrigger.evaluate(
                enabled = watchSwitches.any,
                now = System.currentTimeMillis(),
                lastChangeAt = lastChangeAt,
                lastSyncAt = lastRunAt,
                policy = AUTO_SYNC_POLICY,
                lastSyncFailed = _status.value.failed,
            )
            if (decision.sync) {
                if (accountRepo.currentTokenOrNull() == null) {
                    // 未登录：待处理变化作废；登录后 syncOnLaunch/心跳会强制补一轮。
                    // 必须睡一下再重判——判定会一直返回"该同步"，不休就是忙等空转（烧电）。
                    lastChangeAt = 0L
                    delay(LOGGED_OUT_RECHECK_MS)
                    continue
                }
                if (_status.value.busy) {
                    // 手动/启动/心跳的同步正在跑：不插队，等它结束再判（变化标记保留）
                    delay(BUSY_RECHECK_MS)
                    continue
                }
                lastChangeAt = 0L
                val text = syncNow()
                if (_status.value.failed) {
                    // 失败：重新标成"待处理变化"，让判定按失败重试节流再试（不立刻狂打）
                    lastChangeAt = System.currentTimeMillis()
                    logSync("auto-sync failed: $text")
                }
                continue
            }
            // 睡着等：数据变化把它叫醒，或者时间到（下一次该判定的时刻）
            val eventAt = withTimeoutOrNull(
                decision.waitMs.coerceIn(MIN_WAIT_MS, MAX_SLEEP_MS),
            ) {
                changes.receive()
            }
            if (eventAt != null && eventAt > lastChangeAt) lastChangeAt = eventAt
        }
        dataJob?.cancel()
        switchJob.cancel()
    }

    /**
     * 订阅"当前开着的类别"的本地数据变化（Room Flow），变化时往 [into] 里塞一个时间戳。
     *
     * 这些查询刻意只当"闹钟"用，不做内容比对：会话/技能/MCP 复用已有的 observeAll（变化很少），
     * 消息表用 MessageDao.observeChangeTicks() 的 COUNT/MAX 标量（**不 SELECT 内容大字段**）。
     * 每个 Flow 的第一次发射是"订阅时的现状基线"，用 drop(1) 丢掉——否则一订阅就会误触发一次同步。
     */
    private suspend fun publishDataChanges(
        activeSwitches: CloudSyncTrigger.Switches,
        into: SendChannel<Long>,
    ) {
        while (currentCoroutineContext().isActive) {
            try {
                val sources = ArrayList<Flow<Unit>>()
                // 只订阅开关打开的表：关着的类别连查询都不发（省电，也守住"全关零 DB 读"）
                if (activeSwitches.conversations) {
                    sources += conversations.conversations().drop(1).map { Unit }
                    sources += db.messageDao().observeChangeTicks().drop(1).map { Unit }
                }
                if (activeSwitches.skills) sources += skills.skills().drop(1).map { Unit }
                if (activeSwitches.mcp) sources += mcpRepository.servers().drop(1).map { Unit }
                if (sources.isEmpty()) return
                merge(*sources.toTypedArray()).collect {
                    val now = System.currentTimeMillis()
                    // 同步进行中 / 刚结束的静默窗口：这些写入是同步自己产生的"回声"，不算用户变化。
                    // 旧实现靠"指纹没变"识别回声，事件驱动没有指纹，所以改用时间戳过滤
                    // （代价：静默窗口内用户真的改了什么，可能要等下一次变化/安全网才补传）。
                    if (_status.value.busy) return@collect
                    if (now - lastRunAt < AUTO_SYNC_POLICY.quietMs) return@collect
                    into.trySend(now)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Room 查询偶发失败（例如数据库正在迁移/关闭）：退避后重订阅，不带走整个监视
            }
            delay(RESTART_DELAY_MS)
        }
    }

    /** 云端条目是不是"内置 MCP 预设"（官方内容，不该出现在用户数据里）。 */
    private fun isBuiltinMcpContent(contentJson: String): Boolean {
        val url = runCatching {
            val root = Json.parseToJsonElement(contentJson) as? JsonObject ?: return false
            (root["url"] as? JsonPrimitive)?.content.orEmpty()
        }.getOrNull().orEmpty()
        if (url.isBlank()) return false
        return McpPresets.isBuiltin(url, contentSync.mcpPresets.value)
    }

    /**
     * 心跳里的自动同步：任一开关打开 + 距上次超过 15 分钟才跑。
     * 对话内容较大，用防抖控制频率（打开开关 / 手动按钮不受限）。
     *
     * @param force 会员刚恢复时补跑：只绕过 15 分钟防抖，不绕过用户开关/自动同步/登录态。
     */
    suspend fun autoSyncIfDue(force: Boolean = false) {
        // 会员专属：非会员不发起任何请求（避免 403 风暴/日志噪音）
        if (!isCloudSyncEntitled()) return
        val s = settings.settings.first()
        val any = s.cloudSyncSkills || s.cloudSyncMcp || s.cloudSyncMemory || s.cloudSyncConversations
        if (!any) return
        if (!s.cloudSyncAuto) return
        if (!force) {
            val last = prefs.getLong(KEY_LAST_AUTO, 0L)
            if (System.currentTimeMillis() - last < AUTO_INTERVAL_MS) return
        }
        if (accountRepo.currentTokenOrNull() == null) return
        // 已有同步在跑：不重复触发，也不写"上次自动同步时间"（否则会把下一次窗口推后 15 分钟）
        if (_status.value.busy) return
        prefs.edit().putLong(KEY_LAST_AUTO, System.currentTimeMillis()).apply()
        syncNow()
    }

    /**
     * 启动/登录后的同步：只要开着任一类云同步，就**强制**跑一轮（不受 15 分钟防抖限制）。
     *
     * 目的（用户要求）：每次进入软件、登录成功后，马上把该账号云端已有的数据拉下来
     * ——换机/重装/重新登录后不用等下一个 15 分钟周期。界面顶部会显示一行
     * 「正在同步云端数据…」，不阻塞操作。
     *
     * 返回 null：没开开关 / 未登录 / 已有一条同步在跑（此时不重复触发）。
     */
    suspend fun syncOnLaunch(): String? {
        // 会员专属（2026-10-28）：非会员登录/启动也不发起同步；会员恢复由 startAutoWatch 补跑。
        if (!CloudSyncRules.shouldRunCloudSync(
                isCloudSyncEntitled(),
                accountRepo.currentTokenOrNull() != null,
            )
        ) {
            return null
        }
        val s = settings.settings.first()
        val any = s.cloudSyncSkills || s.cloudSyncMcp || s.cloudSyncMemory || s.cloudSyncConversations
        if (!s.cloudSyncAuto) return null
        if (!CloudSyncRules.shouldLaunchSync(any, accountRepo.currentTokenOrNull() != null, _status.value.busy)) {
            return null
        }
        logSync("launch-sync start")
        val text = syncNow()
        logSync("launch-sync done: " + text)
        return text
    }

    private fun logSync(message: String) {
        runCatching { android.util.Log.i("KaiCloudSync", message) }
    }

    // ---------- 主流程 ----------

    private suspend fun runOnce(): String {
        // 兜底门禁：任何调用路径（手动/启动/自动/未来新增）都不给非会员发请求。
        if (!isCloudSyncEntitled()) return cloudSyncLockedText()
        val token = accountRepo.currentTokenOrNull() ?: return "未登录，云同步需要先登录"
        return try {
            runOnceWithToken(token)
        } catch (u: KaiAccountClient.Unauthorized) {
            // token 到期（PocketBase 默认有效期有限）：先续一次再重试整轮。
            // rev/哈希都存在本地，重试幂等；续期失败才是真失效（被删号/被封禁），
            // 交由上层心跳路径处理登出。
            val fresh = accountRepo.refreshSession() ?: throw u
            runOnceWithToken(fresh)
        }
    }

    private suspend fun runOnceWithToken(token: String): String {
        val s = settings.settings.first()
        val parts = ArrayList<String>()
        if (s.cloudSyncSkills) parts += summarize("技能", syncKind(token, KIND_SKILLS))
        if (s.cloudSyncMcp) parts += summarize("MCP", syncKind(token, KIND_MCP))
        if (s.cloudSyncMemory) {
            parts += summarize("经验", syncKind(token, KIND_EXPERIENCE))
            parts += summarize("笔记", syncKind(token, KIND_NOTES))
        }
        if (s.cloudSyncConversations) {
            val (cUp, cDown, cRemoved) = syncConversations(token)
            parts += summarizeConv(cUp, cDown, cRemoved)
        }
        return if (parts.isEmpty()) "没有开启任何同步类别" else parts.joinToString("；")
    }

    private data class KindResult(
        val up: Int = 0,
        val down: Int = 0,
        val deleted: Int = 0,
        val conflicts: Int = 0,
        /** 服务端 409 截断后“本轮没返回、等全量对账才能收敛”的冲突数。 */
        val deferred: Int = 0,
    ) {
        val quiet: Boolean get() = up == 0 && down == 0 && deleted == 0 && conflicts == 0 && deferred == 0
    }

    private fun summarize(name: String, r: KindResult): String {
        if (r.quiet) return "$name 已是最新"
        val bits = ArrayList<String>()
        if (r.up > 0) bits += "上传${r.up}"
        if (r.down > 0) bits += "恢复${r.down}"
        if (r.deleted > 0) bits += "清理${r.deleted}"
        if (r.conflicts > 0) bits += "已合并冲突${r.conflicts}"
        if (r.deferred > 0) bits += "待收敛冲突${r.deferred}"
        return "$name " + bits.joinToString("/")
    }

    private fun summarizeConv(up: Int, down: Int, removed: Int): String {
        if (up == 0 && down == 0 && removed == 0) return "对话 已是最新"
        val bits = ArrayList<String>()
        if (up > 0) bits += "备份${up}"
        if (down > 0) bits += "恢复${down}"
        if (removed > 0) bits += "删除同步${removed}"
        return "对话 " + bits.joinToString("/")
    }

    private suspend fun syncKind(token: String, kind: String): KindResult = withContext(Dispatchers.IO) {
        val local = listLocal(kind)
        // Wave1-C：增量拉。24h 内用上次 server_time 作 since；超过 24h（或首次/服务端没给水位）
        // 强制全量一轮，兜住"墓碑被物理清理/服务端数据重建"等增量看不到的差异。
        // 0.1.69 修复：旧版本（0.1.68）在增量拉下会把"本地修改"漏掉不上行，升级后首轮强制全量，
        // 把历史漏推的修改补一次，然后才恢复增量。
        val upgradeFullResync = prefs.getInt(KEY_SYNC_STATE_VERSION, 0) < SYNC_STATE_VERSION
        val since = if (upgradeFullResync) null else pullSinceFor(kind)
        val page = account.syncPull(token, kind, since).getOrThrow()
        val tracked = CloudSyncRules.decodeTracked(prefs.getString(KEY_REVS_PREFIX + kind, null))
        var up = 0
        var down = 0
        var deleted = 0
        var conflicts = 0
        var deferred = 0
        val pending = ArrayList<KaiAccountClient.SyncPushItem>()
        val tombstones = ArrayList<String>()
        val cloudKeys = HashSet<String>()

        // ---- 1) 云端 → 本地 ----
        for (item in page.items) {
            if (item.key.isEmpty()) continue
            // 内置 MCP 预设（云端下发的官方内容）不算用户数据：不下载、不推、不记
            // （真机教训：老版本把从"内置预设"加进来的 7 台服务器也传了上去——用户问"这同步的是啥"）
            if (kind == KIND_MCP && isBuiltinMcpContent(item.contentJson)) {
                tracked.remove(item.key)
                continue
            }
            cloudKeys.add(item.key)
            val t = tracked[item.key]
            val localContent = local[item.key]
            val cloudHash = CloudSyncRules.canonicalHash(kind, item.contentJson)
            if (item.deleted) {
                if (t != null && localContent != null) {
                    if (CloudSyncRules.canonicalHash(kind, localContent) == t.hash) {
                        removeLocal(kind, item.key); deleted++
                        tracked.remove(item.key)
                    } else {
                        // 云端已删但我们随后又改了 → 本地留副本并按新条目重建
                        tracked.remove(item.key)
                        pending += KaiAccountClient.SyncPushItem(item.key, 0, localContent)
                    }
                } else {
                    tracked.remove(item.key)
                }
                continue
            }
            if (localContent == null) {
                if (t == null) {
                    applyLocal(kind, item.key, item.contentJson)
                    tracked[item.key] = CloudSyncRules.Tracked(item.rev, cloudHash)
                    down++
                } else {
                    // 我们同步过、本地被用户删了、云端还活着 → 上传墓碑
                    tombstones += item.key
                }
                continue
            }
            // 本地也在
            val localHash = CloudSyncRules.canonicalHash(kind, localContent)
            if (t == null) {
                // 首次启用同步时两边都有：内容相同 → 对齐 rev；不同 → 本地为准推上去
                if (localHash == cloudHash) {
                    tracked[item.key] = CloudSyncRules.Tracked(item.rev, localHash)
                } else {
                    pending += KaiAccountClient.SyncPushItem(item.key, item.rev, localContent)
                }
                continue
            }
            if (localHash == t.hash) {
                // 本地没动：云端更新则落下来
                if (item.rev > t.rev && localHash != cloudHash) {
                    applyLocal(kind, item.key, item.contentJson)
                    tracked[item.key] = CloudSyncRules.Tracked(item.rev, cloudHash)
                    down++
                }
            } else if (item.rev == t.rev) {
                pending += KaiAccountClient.SyncPushItem(item.key, t.rev, localContent)
            } else {
                // 双向都改：云端为准写主名；本地版本另存冲突副本，作为新条目推送
                val conflictKey = CloudSyncRules.conflictKey(kind, item.key, System.currentTimeMillis())
                val conflictContent = CloudSyncRules.buildConflictContent(kind, item.key, conflictKey, localContent)
                if (conflictKey != null && conflictContent != null) {
                    applyLocal(kind, conflictKey, conflictContent)
                    pending += KaiAccountClient.SyncPushItem(conflictKey, 0, conflictContent)
                    conflicts++
                }
                applyLocal(kind, item.key, item.contentJson)
                tracked[item.key] = CloudSyncRules.Tracked(item.rev, cloudHash)
            }
        }

        // ---- 2) 本地 → 云端 ----
        // 全量拉：云端没有的 key 都要推（新条目或云端被删）。
        // 增量拉：page 里只有"变化过的"条目，不能据此推断"云端没有"——只有从未同步过的
        // 本地新条目（tracked 里没有记录）才推；已同步条目的"本地修改"由下面 2.0 专门处理。
        val fullPull = since == null
        for ((key, content) in local) {
            if (key in cloudKeys) continue
            val t = tracked[key]
            if (!fullPull && t != null) continue
            pending += KaiAccountClient.SyncPushItem(key, t?.rev ?: 0, content)
        }

        // ---- 2.0) 增量拉：云端未变、但本地改过的已同步条目必须上行 ----
        // 这是 0.1.68 的真实回归：增量 page 只含"云端变化"的条目，旧逻辑据此判定"本机没改"，
        // 导致已同步文件的普通修改最长要等 24h 全量兜底才上传（窗口内换机=丢修改）。
        // 这里用 tracked.hash（上次成功同步的内容指纹）对比本地内容：变了就推；
        // 云端这一轮没变，所以 tracked.rev 与服务端 cloudRev 必匹配（真变了会出现在 page 里走冲突逻辑）。
        if (!fullPull) {
            val changed = CloudSyncRules.pendingIncrementalPushes(kind, local, tracked, cloudKeys)
            for (key in changed) {
                val t = tracked[key] ?: continue
                val content = local[key] ?: continue
                pending += KaiAccountClient.SyncPushItem(key, t.rev, content)
            }
        }

        // ---- 2.1) 增量拉下补"本机删除"传播 ----
        // 全量拉时"本地没有 + 云端有"会在第 1 步看到；增量拉看不到未变化的云端条目，
        // 所以这里用 tracked（上次已同步过的 key）反向判断：本地没了 = 用户删了 → 推墓碑。
        if (!fullPull) {
            for ((key, _) in tracked) {
                if (local.containsKey(key)) continue
                if (key in cloudKeys) continue
                tombstones += key
            }
        }

        // ---- 3) tracked 里云端本地都没有的 → 忘掉记录 ----
        // 增量拉不能做这个清理（未变化的云端条目不会出现在 page 里），否则会丢 rev 记录、
        // 让后续"双向都改"误走覆盖分支。只在全量拉时清理。
        if (fullPull) {
            tracked.keys.retainAll { it in cloudKeys || it in local }
        }

        // ---- 4) 推送（分批 ≤200）----
        var idx = 0
        while (idx < pending.size) {
            val batch = pending.subList(idx, minOf(idx + 200, pending.size))
            val pushed = account.syncPush(token, kind, batch.toList())
            if (pushed.isSuccess) {
                pushed.getOrNull()?.forEach { (key, rev) ->
                    val content = local[key] ?: batch.firstOrNull { it.key == key }?.contentJson ?: ""
                    tracked[key] = CloudSyncRules.Tracked(rev, CloudSyncRules.canonicalHash(kind, content))
                    up++
                }
            } else {
                val conflict = pushed.exceptionOrNull() as? KaiAccountClient.SyncConflictException
                if (conflict == null) throw pushed.exceptionOrNull() ?: RuntimeException("push failed")
                // A batch is applied item-by-item on the server. Persist the successful
                // subset before resolving conflicts, otherwise every retry re-sends it.
                for ((key, rev) in conflict.applied) {
                    val content = batch.firstOrNull { it.key == key }?.contentJson ?: continue
                    tracked[key] = CloudSyncRules.Tracked(rev, CloudSyncRules.canonicalHash(kind, content))
                    up++
                }
                // 服务端说这批账号下部分 key 云端已更新：按"云端保留 + 本地留副本"收尾
                for ((key, cloud) in conflict.conflicts) {
                    val (cloudRev, cloudJson) = cloud
                    val ourContent = batch.firstOrNull { it.key == key }?.contentJson
                    if (ourContent != null &&
                        CloudSyncRules.canonicalHash(kind, ourContent) != CloudSyncRules.canonicalHash(kind, cloudJson)
                    ) {
                        val conflictKey = CloudSyncRules.conflictKey(kind, key, System.currentTimeMillis())
                        val conflictContent =
                            CloudSyncRules.buildConflictContent(kind, key, conflictKey, ourContent)
                        if (conflictKey != null && conflictContent != null) {
                            applyLocal(kind, conflictKey, conflictContent)
                            runCatching {
                                account.syncPush(
                                    token, kind,
                                    listOf(KaiAccountClient.SyncPushItem(conflictKey, 0, conflictContent)),
                                )
                            }
                            conflicts++
                        }
                    }
                    applyLocal(kind, key, cloudJson)
                    tracked[key] = CloudSyncRules.Tracked(cloudRev, CloudSyncRules.canonicalHash(kind, cloudJson))
                }
                // R5 修复：服务端 409 冲突 >20 条时会截断（conflicts_truncated/conflict_count）。
                // 未返回的 key 的 tracked rev 仍是旧值，而增量拉看不到"云端未变"的条目 →
                // 必须记录 deferred 数并让下一轮强制全量对账（否则它们要等 24h 兜底才收敛）。
                val missing = (conflict.conflictCount - conflict.conflicts.size).coerceAtLeast(0)
                if (conflict.truncated && missing > 0) {
                    deferred += missing
                    prefs.edit().putLong(KEY_FULL_AT_PREFIX + kind, 0L).apply()
                }
            }
            prefs.edit().putString(KEY_REVS_PREFIX + kind, CloudSyncRules.encodeTracked(tracked)).apply()
            idx += 200
        }

        // ---- 5) 上传墓碑 ----
        for (batch in tombstones.chunked(100)) {
            account.syncDelete(token, kind, batch).getOrThrow()
            batch.forEach { tracked.remove(it) }
            deleted += batch.size
            prefs.edit().putString(KEY_REVS_PREFIX + kind, CloudSyncRules.encodeTracked(tracked)).apply()
        }

        // 落盘记录 + MCP 落库后同步索引
        prefs.edit().putString(KEY_REVS_PREFIX + kind, CloudSyncRules.encodeTracked(tracked)).apply()
        // 本轮成功（没抛异常）才推进增量水位：中途失败时下一轮会重新拉到这些变更。
        rememberPullWatermark(kind, page.serverTime, usedSince = since != null)
        if (upgradeFullResync) {
            // 首轮全量成功后才把升级标记落盘（失败保留，下一轮继续全量）
            prefs.edit().putInt(KEY_SYNC_STATE_VERSION, SYNC_STATE_VERSION).apply()
        }
        if (kind == KIND_MCP && (down > 0 || deleted > 0)) {
            runCatching { mcpRepository.syncFromDisk() }
        }
        KindResult(up = up, down = down, deleted = deleted, conflicts = conflicts, deferred = deferred)
    }

    // ---------- 各类目的"本地枚举 / 落盘 / 删除" ----------

    @Serializable
    private data class SkillPayload(val name: String, val description: String = "", val content: String)

    @Serializable
    private data class TextPayload(val text: String)

    /** 本类目的本地条目：key → 内容 JSON（与云端条目同构，供哈希比对）。 */
    private suspend fun listLocal(kind: String): Map<String, String> = when (kind) {
        KIND_SKILLS -> skills.listAll().filter { !it.builtin }.associate { s ->
            CloudSyncRules.skillKey(s.name) to
                json.encodeToString(SkillPayload.serializer(), SkillPayload(s.name, s.description, s.content))
        }

        KIND_MCP -> mcpStore.scan().also { check(it.available) { "MCP 配置目录暂不可读" } }.items
            // 内置预设（云端下发的官方条目）不算用户数据，不上传
            .filter { !McpPresets.isBuiltin(it.url, contentSync.mcpPresets.value) }
            .associate { f ->
                CloudSyncRules.mcpKey(f.name) to json.encodeToString(McpServerFile.serializer(), f)
            }

        KIND_EXPERIENCE, KIND_NOTES -> {
            val dir = if (kind == KIND_EXPERIENCE) "experience" else "notes"
            val folder = File(context.filesDir, dir)
            val files = if (!folder.exists()) emptyList() else {
                checkNotNull(folder.listFiles()) { "记忆目录暂不可读：$dir" }
                    .filter { it.isFile && it.extension.equals("md", true) }
            }
            files.associate { f ->
                check(f.length() <= MAX_TEXT_ITEM_BYTES) { "记忆文件超出同步大小限制：${f.name}" }
                val text = f.readText()
                "$dir/${f.name}" to json.encodeToString(TextPayload.serializer(), TextPayload(text))
            }
        }

        else -> emptyMap()
    }

    private suspend fun applyLocal(kind: String, key: String, contentJson: String) {
        when (kind) {
            KIND_SKILLS -> {
                val p = json.decodeFromString(SkillPayload.serializer(), contentJson)
                check(p.name.isNotBlank()) { "技能名称为空" }
                val existing = skills.findByName(p.name)
                skills.upsert(
                    SkillEntity(
                        id = existing?.id ?: 0L,
                        name = p.name,
                        description = p.description,
                        content = p.content,
                        enabled = existing?.enabled ?: true,
                        builtin = false,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    ),
                )
            }

            KIND_MCP -> {
                val f = json.decodeFromString(McpServerFile.serializer(), contentJson)
                check(f.name.isNotBlank() && f.url.isNotBlank()) { "MCP 配置不完整" }
                mcpStore.write(f.name, f.url, f.headers, f.allowPrivate, f.enabled, f.description).getOrThrow()
            }

            KIND_EXPERIENCE, KIND_NOTES -> {
                check(CloudSyncRules.isSafeMemoryKey(key)) { "记忆文件名无效" }
                val p = json.decodeFromString(TextPayload.serializer(), contentJson)
                val file = File(context.filesDir, key)
                file.parentFile?.mkdirs()
                file.writeText(p.text)
            }
        }
    }

    private suspend fun removeLocal(kind: String, key: String) {
        when (kind) {
            KIND_SKILLS -> {
                val safe = key.removePrefix("skills/").removeSuffix("/SKILL.md")
                skills.listAll().firstOrNull { !it.builtin && AgentFolders.safeName(it.name) == safe }
                    ?.let { skills.delete(it.id) }
            }

            KIND_MCP -> {
                check(CloudSyncRules.isSafeMcpKey(key)) { "MCP 文件名无效" }
                val scan = mcpStore.scan()
                check(scan.available) { "MCP 配置目录暂不可读" }
                val name = scan.items.firstOrNull { CloudSyncRules.mcpKey(it.name) == key }?.name
                if (name != null) check(mcpStore.delete(name)) { "本地 MCP 配置删除失败" }
            }

            KIND_EXPERIENCE, KIND_NOTES -> {
                check(CloudSyncRules.isSafeMemoryKey(key)) { "记忆文件名无效" }
                val file = File(context.filesDir, key)
                check(!file.exists() || file.delete()) { "本地记忆文件删除失败" }
            }
        }
    }

    // ---------- 对话同步（上传 / 恢复 / 删除传播，一次跑完） ----------

    /**
     * 1) 本地删除写入云端墓碑；失败保留映射，以便重试。
     * 2) 新会话使用随机云端 id；完整消息块先上传，再以 rev 校验提交快照元数据。
     * 3) 云端变化恢复本地；双方修改则保留两份，墓碑不能抹掉本地新修改。
     * 4) 恢复前校验消息块和总数，再在事务内导入；未完成的快照下轮重试。
     *
     * 空会话（0 条消息）两个方向都不动——不值当占云端 id、也不恢复垃圾。
     * @return (上传数, 恢复数, 删除传播数)
     */
    private suspend fun syncConversations(token: String): Triple<Int, Int, Int> = withContext(Dispatchers.IO) {
        // Wave1-C：conv_meta 也走增量拉（24h 兜底全量）。但"待恢复会话"需要完整云端元数据
        // （恢复逻辑靠 meta 的 snapshot_id），而增量拉看不到未变化的记录 →
        // 存在"有云端映射但本机 0 条消息"的会话时强制全量拉一轮。
        // 0.1.69：升级后首轮也强制全量（与 syncKind 同一标记）。
        val upgradeFullResync = prefs.getInt(KEY_SYNC_STATE_VERSION, 0) < SYNC_STATE_VERSION ||
            prefs.getInt(KEY_CONV_FULL_VERSION, 0) < CONV_FULL_VERSION
        val needFullConvPull = conversations.listConversations().any { conv ->
            prefs.getLong(KEY_L2C_PREFIX + conv.id, 0L) > 0 && conversations.countMessages(conv.id) == 0
        }
        val convSince = if (needFullConvPull || upgradeFullResync) null else pullSinceFor(KIND_CONV_META)
        val page = account.syncPull(token, KIND_CONV_META, convSince).getOrThrow()
        check(page.protocolVersion >= 2) { "服务器需要升级同步协议，已保留本地对话，请稍后重试" }
        val cloudItems = page.items.filter { CloudSyncRules.convIdFromMetaKey(it.key) != null }
        // 2026-11-19 排查"云端有话题但下拉不恢复"：把拉取的关键数字记进日志（无隐私内容）。
        logSync(
            "conv pull since=" + (convSince ?: "FULL") +
                " raw=" + page.items.size + " meta=" + cloudItems.size +
                " deleted=" + cloudItems.count { it.deleted },
        )
        val cloudByKey = cloudItems.associateBy { it.key }
        var up = 0
        var down = 0
        var removed = 0

        // ---- 1) 本机删除检测（与上次记录的会话集合对比） ----
        val currentConvs = conversations.listConversations()
        val currentIds = currentConvs.map { it.id }.toSet()
        val known = prefs.getStringSet(KEY_KNOWN_IDS, null)
            ?.mapNotNull { it.toLongOrNull() }?.toSet()
        val goneIds = HashSet<Long>()
        val justTombstoned = HashSet<String>()
        val pendingDeletes = HashSet<Long>()
        val suppressedKeys = HashSet<String>()
        val restoreExisting = HashMap<Long, String>()
        if (known != null) {
            for (gone in known - currentIds) {
                val cloudId = prefs.getLong(KEY_L2C_PREFIX + gone, 0L)
                if (cloudId > 0) {
                    val key = "conv_$cloudId"
                    suppressedKeys.add(key)
                    if (account.syncDelete(token, KIND_CONV_META, listOf(key)).isFailure) {
                        // Keep the mapping + known id so a failed delete is
                        // retried next sync and is never restored in this run.
                        pendingDeletes.add(gone)
                        continue
                    }
                    justTombstoned.add(key)
                    removed++
                    prefs.edit()
                        .remove(KEY_L2C_PREFIX + gone)
                        .remove(KEY_CONV_COUNT_PREFIX + gone)
                        .remove(KEY_CONV_HASH_PREFIX + gone)
                        .remove(KEY_CONV_REV_PREFIX + gone)
                        .apply()
                }
                goneIds.add(gone)
            }
        }
        if (goneIds.isNotEmpty()) {
            // 恢复出来的会话被删 → c2l / l2c 两向映射都要断
            val edit = prefs.edit()
            for (item in cloudItems) {
                val cloudId = CloudSyncRules.convIdFromMetaKey(item.key) ?: continue
                val local = prefs.getLong(KEY_C2L_PREFIX + cloudId, 0L)
                if (local > 0 && local in goneIds) {
                    edit.remove(KEY_C2L_PREFIX + cloudId).remove(KEY_L2C_PREFIX + local)
                }
            }
            edit.apply()
        }

        // ---- 2) 本机 → 云端 ----
        val toUpload = currentConvs.sortedByDescending { it.updatedAt }
        for (conv in toUpload) {
            val msgs = conversations.listMessages(conv.id)
            val count = msgs.size
            if (count <= 0) continue // 空会话不上传
            var cloudId = prefs.getLong(KEY_L2C_PREFIX + conv.id, 0L)
            if (cloudId <= 0) {
                // Local auto-increment ids and message counts are not global
                // identity. Independent devices must not claim the same id.
                cloudId = (java.util.UUID.randomUUID().mostSignificantBits ushr 11).coerceAtLeast(1L)
                prefs.edit().putLong(KEY_L2C_PREFIX + conv.id, cloudId)
                    .putLong(KEY_C2L_PREFIX + cloudId, conv.id).apply()
            }
            val remote = cloudByKey["conv_$cloudId"]
            // R4-P0：下面三个"保留本地分支/云端已删/老账本升级"分支会把 cloudId 换成新的随机 id。
            // 换新后云端没有这条记录，expectedRev 必须是 0（而不是旧 remote/lastRev）；
            // 同时要清掉旧的跟踪值，否则下一轮仍拿旧 rev 提交 → 永久 409、该会话永远没有云端备份。
            val originalCloudId = cloudId
            val payload = msgs.map { message -> message.toCloudJson(json) }
            val contentHash = CloudSyncRules.conversationHash(conv.title, msgs)
            val lastHash = prefs.getString(KEY_CONV_HASH_PREFIX + conv.id, null)
            val lastRev = prefs.getInt(KEY_CONV_REV_PREFIX + conv.id, -1)
            // 增量拉时"未变化的云端会话"不会出现在 page 里（remote=null），不能当成新建：
            // 本地记录过 lastRev 且内容 hash 没变 → 已同步且无变化，直接跳过；
            // 内容变了 → 用 lastRev 作为 expectedRev 提交，否则服务端会 409 snapshot_conflict。
            if (remote == null && lastHash == contentHash && lastRev >= 0) continue
            if (remote?.deleted == true) {
                // A remote delete must not erase locally edited content. Give
                // the local copy a new cloud identity; unchanged copies can be
                // removed by the tombstone stage below.
                if (lastHash == contentHash) continue
                prefs.edit().remove(KEY_C2L_PREFIX + cloudId).apply()
                cloudId = (java.util.UUID.randomUUID().mostSignificantBits ushr 11).coerceAtLeast(1L)
                prefs.edit().putLong(KEY_L2C_PREFIX + conv.id, cloudId)
                    .putLong(KEY_C2L_PREFIX + cloudId, conv.id).apply()
            } else if (remote != null && lastRev >= 0 && remote.rev != lastRev) {
                if (lastHash == contentHash) {
                    restoreExisting[conv.id] = contentHash
                    continue
                }
                // Both devices changed: preserve our branch under a new id
                // and restore the cloud version as a separate conversation.
                prefs.edit().remove(KEY_C2L_PREFIX + cloudId).apply()
                cloudId = (java.util.UUID.randomUUID().mostSignificantBits ushr 11).coerceAtLeast(1L)
                prefs.edit().putLong(KEY_L2C_PREFIX + conv.id, cloudId)
                    .putLong(KEY_C2L_PREFIX + cloudId, conv.id).apply()
            } else if (remote != null && lastRev < 0) {
                // Upgrade from the old count-based ledger: content equality
                // was never established. Preserve both versions once.
                prefs.edit().remove(KEY_C2L_PREFIX + cloudId).apply()
                cloudId = (java.util.UUID.randomUUID().mostSignificantBits ushr 11).coerceAtLeast(1L)
                prefs.edit().putLong(KEY_L2C_PREFIX + conv.id, cloudId)
                    .putLong(KEY_C2L_PREFIX + cloudId, conv.id).apply()
            } else if (lastHash == contentHash && remote != null) {
                continue
            }
            val cloudIdReassigned = cloudId != originalCloudId
            if (cloudIdReassigned) {
                // 新 id = 云端不存在这条记录：清空旧 hash/rev，下一轮不会再用旧 rev 提交，
                // 也不会因为 lastHash==contentHash 而误判"已同步"跳过上传。
                prefs.edit()
                    .remove(KEY_CONV_HASH_PREFIX + conv.id)
                    .putInt(KEY_CONV_REV_PREFIX + conv.id, -1)
                    .apply()
            }
            val chunks = payload.chunked(BLOCK_MSGS)
            val meta = buildJsonObject {
                put("title", conv.title)
                put("updated_at", conv.updatedAt)
                put("count", count)
                put("local_convs", buildJsonArray { add(JsonPrimitive(cloudId)) })
                put("device", android.os.Build.MODEL.orEmpty())
                put("snapshot_id", contentHash)
                put("block_count", chunks.size)
            }
            // Upload immutable versioned blocks first, commit metadata last.
            var seq = 1
            chunks.forEach { chunk ->
                val content = buildJsonObject {
                    put("message_count", chunk.size)
                    put("messages", buildJsonArray { chunk.forEach { add(it) } })
                }
                val result = account.syncConversationBlocks(
                    token, cloudId, seq, chunk.size, content.toString(), snapshotId = contentHash,
                ).getOrThrow()
                check(result == "stored") { "没有确认保存完整对话，请稍后重试" }
                seq++
            }
            val metaCommit = account.syncConversationMeta(
                token, cloudId, count, meta.toString(),
                expectedRev = CloudSyncRules.expectedRevForSync(
                    cloudIdReassigned = cloudIdReassigned,
                    remoteRev = remote?.rev,
                    lastRev = lastRev,
                ),
            )
            if (metaCommit.isFailure) {
                // R4-P0 回滚覆盖：单会话提交失败（409 snapshot_conflict / 网络）不拖垮整轮。
                // 清本地跟踪 + 下轮强制全量对账，其它会话继续；否则一个坏会话会让整轮同步永远失败。
                prefs.edit()
                    .remove(KEY_CONV_HASH_PREFIX + conv.id)
                    .putInt(KEY_CONV_REV_PREFIX + conv.id, -1)
                    .putLong(KEY_FULL_AT_PREFIX + KIND_CONV_META, 0L)
                    .apply()
                logSync("conv meta commit failed conv=" + conv.id + " cloud=" + cloudId +
                    " err=" + (metaCommit.exceptionOrNull()?.message ?: "unknown"))
                continue
            }
            val committedRev = metaCommit.getOrThrow()
            prefs.edit()
                .putInt(KEY_CONV_COUNT_PREFIX + conv.id, count)
                .putString(KEY_CONV_HASH_PREFIX + conv.id, contentHash)
                .putInt(KEY_CONV_REV_PREFIX + conv.id, committedRev)
                .apply()
            up++
        }

        // ---- 3) 云端 → 本机（恢复缺失的对话；墓碑则传播删除） ----
        val presentCloudKeys = LinkedHashSet<String>()
        for (conv in conversations.listConversations()) {
            val cid = prefs.getLong(KEY_L2C_PREFIX + conv.id, 0L)
            if (cid > 0) presentCloudKeys.add("conv_$cid")
        }
        // 2026-11-19 排查：恢复阶段的分流数字（为什么 down=0 一眼可见）。
        val skipExisting = cloudItems.count { it.key in presentCloudKeys }
        val skipDeleted = cloudItems.count { it.deleted }
        val skipEmpty = cloudItems.count {
            !it.deleted && it.key !in presentCloudKeys && CloudSyncRules.convCount(it.contentJson) <= 0
        }
        logSync(
            "conv restore present=" + presentCloudKeys.size +
                " skipExisting=" + skipExisting + " skipDeleted=" + skipDeleted + " skipEmpty=" + skipEmpty,
        )
        for (item in cloudItems) {
            val cloudId = CloudSyncRules.convIdFromMetaKey(item.key) ?: continue
            if (item.deleted) {
                // 另一台设备删的：本机有对应会话就一起删
                val local = prefs.getLong(KEY_C2L_PREFIX + cloudId, 0L).takeIf { it > 0 }
                    ?: conversations.listConversations().firstOrNull {
                        prefs.getLong(KEY_L2C_PREFIX + it.id, 0L) == cloudId
                    }?.id ?: 0L
                if (local > 0 && local in currentIds) {
                    val deleted = conversations.deleteSyncedConversationIfUnchanged(
                        local, prefs.getString(KEY_CONV_HASH_PREFIX + local, null),
                    )
                    if (deleted) removed++
                    // If content changed while pull was in flight, detach it
                    // from the tombstone and preserve it for a fresh upload.
                }
                prefs.edit()
                    .remove(KEY_C2L_PREFIX + cloudId)
                    .remove(KEY_L2C_PREFIX + local)
                    .remove(KEY_CONV_COUNT_PREFIX + local)
                    .remove(KEY_CONV_HASH_PREFIX + local)
                    .remove(KEY_CONV_REV_PREFIX + local)
                    .apply()
                continue
            }
            if (item.key in justTombstoned) continue // 本机刚删的，本轮别拉回来
            if (item.key in suppressedKeys) continue // 等待重试删除，不恢复
            if (item.key in presentCloudKeys) continue // 本机已有
            val count = CloudSyncRules.convCount(item.contentJson)
            if (count <= 0) continue // 空会话不值当恢复
            val title = CloudSyncRules.convTitle(item.contentJson)
            val localId = conversations.createConversation(title)
            prefs.edit()
                .putLong(KEY_C2L_PREFIX + cloudId, localId)
                .putLong(KEY_L2C_PREFIX + localId, cloudId)
                .apply()
            presentCloudKeys.add(item.key)
            down++
        }

        // ---- 4) 消息块 → 刚恢复的空会话（按 seq 排序，避免 b10 排在 b2 前面） ----
        val pendingRestore = conversations.listConversations().any { conv ->
            prefs.getLong(KEY_L2C_PREFIX + conv.id, 0L) > 0 && conversations.countMessages(conv.id) == 0
        }
        if (pendingRestore || restoreExisting.isNotEmpty()) {
            val blocks = account.syncPull(token, KIND_CONV_BLOCK).getOrThrow()
            val aliveIds = conversations.listConversations().map { it.id }.toSet()
            val byCloud = blocks.items.filter { !it.deleted }
                .filter { CloudSyncRules.convIdFromBlockKey(it.key) != null }
                .sortedBy { CloudSyncRules.convBlockSeq(it.key) }
                .groupBy { CloudSyncRules.convIdFromBlockKey(it.key) }
            for ((cloudId, items) in byCloud) {
                if (cloudId == null) continue
                val localId = prefs.getLong(KEY_C2L_PREFIX + cloudId, 0L)
                if (localId == 0L || localId !in aliveIds) continue
                if (conversations.countMessages(localId) > 0 && localId !in restoreExisting) continue
                val remote = cloudByKey["conv_$cloudId"] ?: continue
                val selected = CloudSyncRules.committedBlocks(remote.contentJson, items)
                val msgs = ArrayList<ConversationRepository.ImportedMessage>()
                selected.forEach { item ->
                    val o = runCatching { json.parseToJsonElement(item.contentJson) as? JsonObject }.getOrNull()
                        ?: return@forEach
                    val arr = o["messages"] as? JsonArray ?: return@forEach
                    for (el in arr) {
                        val m = el as? JsonObject ?: continue
                        msgs.add(
                            ConversationRepository.ImportedMessage(
                                role = (m["role"] as? JsonPrimitive)?.content.orEmpty(),
                                content = (m["content"] as? JsonPrimitive)?.content.orEmpty(),
                                createdAt = ((m["created_at"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                                    ?: 0.0).toLong(),
                                toolCallsJson = m["tool_calls"]?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.toString(),
                                toolCallId = (m["tool_call_id"] as? JsonPrimitive)?.content,
                                toolName = (m["tool_name"] as? JsonPrimitive)?.content,
                                toolOk = (m["tool_ok"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull(),
                                elapsedMs = (m["elapsed_ms"] as? JsonPrimitive)?.content?.toLongOrNull(),
                                promptTokens = (m["prompt_tokens"] as? JsonPrimitive)?.content?.toIntOrNull(),
                                completionTokens = (m["completion_tokens"] as? JsonPrimitive)?.content?.toIntOrNull(),
                                cachedTokens = (m["cached_tokens"] as? JsonPrimitive)?.content?.toIntOrNull(),
                                modelId = (m["model_id"] as? JsonPrimitive)?.content,
                                thinking = (m["thinking"] as? JsonPrimitive)?.content,
                                attachmentsJson = (m["attachments"] as? JsonPrimitive)?.content,
                            ),
                        )
                    }
                }
                // Validate the whole snapshot before touching the local DB.
                val expectedCount = CloudSyncRules.convCount(remote.contentJson)
                if (CloudSyncRules.snapshotId(remote.contentJson).isBlank() && msgs.size > expectedCount) {
                    while (msgs.size > expectedCount) msgs.removeAt(msgs.lastIndex)
                }
                check(msgs.size == expectedCount) { "对话消息尚未完整，请稍后重试" }
                val n = conversations.importMessages(
                    localId, msgs, expectedExistingHash = restoreExisting[localId],
                    title = CloudSyncRules.convTitle(remote.contentJson),
                )
                if (n > 0) {
                    val restored = conversations.listMessages(localId)
                    prefs.edit().putInt(KEY_CONV_COUNT_PREFIX + localId, n)
                        .putInt(KEY_CONV_REV_PREFIX + localId, remote.rev)
                        .putString(KEY_CONV_HASH_PREFIX + localId,
                            CloudSyncRules.conversationHash(CloudSyncRules.convTitle(remote.contentJson), restored))
                        .apply()
                }
            }
        }

        // ---- 5) 记录本次看到的会话集合（下次据此检测删除） ----
        prefs.edit()
            .putStringSet(KEY_KNOWN_IDS,
                (conversations.listConversations().map { it.id } + pendingDeletes).map { it.toString() }.toSet())
            .apply()
        // 本轮成功才推进 conv_meta 增量水位（失败时下轮重新拉，避免漏应用）。
        rememberPullWatermark(KIND_CONV_META, page.serverTime, usedSince = convSince != null)
        if (upgradeFullResync) {
            prefs.edit()
                .putInt(KEY_SYNC_STATE_VERSION, SYNC_STATE_VERSION)
                .putInt(KEY_CONV_FULL_VERSION, CONV_FULL_VERSION)
                .apply()
        }
        Triple(up, down, removed)
    }

    // ---------- Wave1-C：拉取增量水位（since）----------

    /**
     * 本轮用哪个 since 拉某类目：
     * - 没有水位（首次/服务端没给 server_time）→ null = 全量；
     * - 距上次全量超过 [CloudSyncRules.FULL_RESYNC_MS]（24h）→ null = 强制全量兜底
     *   （兜住墓碑被物理清理、服务端数据重建等增量看不到的差异）。
     */
    private fun pullSinceFor(kind: String, now: Long = System.currentTimeMillis()): String? {
        val since = prefs.getString(KEY_SINCE_PREFIX + kind, null)
        val lastFullAt = prefs.getLong(KEY_FULL_AT_PREFIX + kind, 0L)
        return if (CloudSyncRules.shouldUseSince(since, lastFullAt, now)) since else null
    }

    /**
     * 一轮成功应用后记录水位。
     * [usedSince] = false 表示这一轮是全量（重置 24h 全量兜底计时）；true 表示增量（保留上次全量时间）。
     * 服务端没给 server_time 时清掉水位，下轮回到全量。
     */
    private fun rememberPullWatermark(kind: String, serverTime: String, usedSince: Boolean) {
        val edit = prefs.edit()
        if (serverTime.isBlank()) {
            edit.remove(KEY_SINCE_PREFIX + kind).remove(KEY_FULL_AT_PREFIX + kind)
        } else {
            edit.putString(KEY_SINCE_PREFIX + kind, serverTime)
            if (!usedSince) edit.putLong(KEY_FULL_AT_PREFIX + kind, System.currentTimeMillis())
        }
        edit.apply()
    }

    private companion object {
        const val KIND_SKILLS = "skills"
        const val KIND_MCP = "mcp"
        const val KIND_EXPERIENCE = "experience"
        const val KIND_NOTES = "notes"
        const val KIND_CONV_META = "conv_meta"
        const val KIND_CONV_BLOCK = "conv_block"
        const val KEY_REVS_PREFIX = "revs_"
        /** Wave1-C：每类目的增量水位（上次 pull 的 server_time）与最近一次全量同步时间。 */
        const val KEY_SINCE_PREFIX = "since_"
        const val KEY_FULL_AT_PREFIX = "full_at_"
        /** 增量同步“状态版本”：低于当前值的旧安装首轮强制全量（补推 0.1.68 漏掉的本地修改）。 */
        const val KEY_SYNC_STATE_VERSION = "sync_state_version"
        // 2026-11-19 2→4：修复"云端有话题但恢复 0 条"（content 三态解码）后强制全量一轮，
        // 让所有老客户端把历史上被 skipEmpty 的云端话题补恢复回来。
        const val SYNC_STATE_VERSION = 4
        /**
         * 对话单独的首轮全量标记（2026-11-19 补）：
         * [SYNC_STATE_VERSION] 是四类数据（技能/MCP/经验/笔记）与对话共用的，但四个数据开关
         * 开着、对话开关关着的安装会在 syncKind 里先把标记落盘 —— 等用户之后打开对话同步时，
         * upgradeFullResync 已经是 false，只走增量；而历史上被 skipEmpty 的云端话题不会出现在
         * 增量页里，等于永远补不回来（真机实测：云端 41 条存活话题，本机只恢复了 31 条）。
         * 对话必须有独立标记：只有对话同步真的跑完一轮全量才落盘；开关关着就一直保留。
         */
        const val KEY_CONV_FULL_VERSION = "conv_full_version"
        const val CONV_FULL_VERSION = 1
        const val KEY_LAST_AUTO = "last_auto"
        /** 上次同步时本机有哪些会话（id 集合）：下次对比出"用户删了哪些"。 */
        const val KEY_KNOWN_IDS = "known_conv_ids"
        const val KEY_CONV_COUNT_PREFIX = "conv_count_"
        const val KEY_CONV_HASH_PREFIX = "conv_hash_"
        const val KEY_CONV_REV_PREFIX = "conv_rev_"
        const val KEY_L2C_PREFIX = "l2c_"
        const val KEY_C2L_PREFIX = "c2l_"
        const val AUTO_INTERVAL_MS = 15 * 60 * 1000L
        /** 同步失败后的自动重试冷却：5 分钟内不再自动触发（手动同步不受限）。 */
        const val FAILURE_BACKOFF_MS = 5 * 60 * 1000L
        /**
         * 单会话上传的字符上限（约 3MB 字符）：超大对话直接跳过备份，避免把服务端 JS/内存拖垮。
         * 用户数据仍在本机，不影响使用；这是 2026-10-25 真机事故的服务端保护阀。
         */
        /**
         * 自动同步的时间窗口（2 秒防抖 / 同步后 5 秒静默 / 5 分钟安全网 / 60 秒失败重试 /
         * 15 秒最小间隔 / 全关时 60 秒空闲）集中在 [CloudSyncTrigger.Policy] 定义，判定逻辑一并单测。
         */
        private val AUTO_SYNC_POLICY = CloudSyncTrigger.Policy()
        /** 主循环睡眠的最小粒度：判定给 0 时也不忙等（防烧 CPU/电）。 */
        const val MIN_WAIT_MS = 200L
        /** 单次最长睡眠：最多 60 秒重新判定一次（改系统时间/被系统挂起后也能自愈；这一路不读 DB）。 */
        const val MAX_SLEEP_MS = 60_000L
        /** 已有同步在跑时的复查间隔。 */
        const val BUSY_RECHECK_MS = 1_000L
        /** 开关开着但未登录时的复查间隔（登录后由 syncOnLaunch/心跳强制补一轮）。 */
        const val LOGGED_OUT_RECHECK_MS = 60_000L
        /** 监视/数据订阅意外退出后的重启退避。 */
        const val RESTART_DELAY_MS = 10_000L
        /**
         * 非会员（或权益快照过期）时自动同步循环的复查间隔：
         * 会员可能在任意时刻兑换/续费，恢复后由 startAutoWatch 的监听立即补跑，这里只是兜底。
         */
        const val ENTITLEMENT_RECHECK_MS = 60_000L
        const val BLOCK_MSGS = 50
        const val MAX_TEXT_ITEM_BYTES = 512L * 1024
    }
}

/**
 * 自动同步"何时该跑一轮"的纯决策（不依赖 Android/Room，可直接单测）。
 *
 * 为什么单独抽出来：触发层的坑几乎全在时间窗——防抖、同步自身写库产生的回声、失败重试节流、
 * 安全网兜底。这些逻辑埋在协程循环里既难验证也容易被改坏，所以判定全部收在这里；
 * [CloudSyncRepository.watchLoop] 只负责"喂时间戳 + 按结果 sleep / 同步"。
 *
 * 判定顺序（有未消费的变化时）：防抖 → 静默窗口 → 失败重试节流 → 最小同步间隔 → 同步。
 * 没有未消费的变化时：安全网到点补一轮（兜住没有数据库监听的文本类 / 漏掉的事件）。
 */
internal object CloudSyncTrigger {

    /** 四个云同步开关（与设置页一一对应；任一打开才会自动同步）。 */
    data class Switches(
        val skills: Boolean = false,
        val mcp: Boolean = false,
        val memory: Boolean = false,
        val conversations: Boolean = false,
    ) {
        /** 任一开关打开 = 自动同步该怎么跑；全关时连数据库都不读。 */
        val any: Boolean get() = skills || mcp || memory || conversations
    }

    /** 触发判定用到的时间窗口（毫秒）。 */
    data class Policy(
        /** 变化后防抖：连续改动合并成一次同步。 */
        val debounceMs: Long = 2_000L,
        /** 同步结束后的静默窗口：这段里的写入大概率是同步自己产生的回声。 */
        val quietMs: Long = 5_000L,
        /** 安全网：没有变化事件时，最多隔这么久兜底同步一轮。 */
        val safetyNetMs: Long = 5 * 60_000L,
        /** 上一轮失败后的重试节流：网络恢复后重试，但不允许每几秒狂打接口。 */
        val failureRetryMs: Long = 60_000L,
        /** 自动同步最小间隔：聊天/长任务期间写库很频繁，必须限速。 */
        val minIntervalMs: Long = 15_000L,
        /** 四个开关全关时的最长睡眠（只等设置 Flow，不碰数据库）。 */
        val idleMs: Long = 60_000L,
    )

    /**
     * 判定结果。
     *
     * @property sync 现在就该跑一轮同步
     * @property waitMs [sync]=false 时再等多少毫秒重新判定（恒 > 0，避免主循环忙等）
     */
    data class Decision(val sync: Boolean, val waitMs: Long)

    /** 统一的"继续等"结果：等待时间至少 1ms，保证主循环不会 0 延迟空转。 */
    private fun wait(ms: Long): Decision = Decision(sync = false, waitMs = ms.coerceAtLeast(1L))

    /**
     * 核心判定。
     *
     * @param enabled 任一同步开关打开（全关 → 永不自动同步）
     * @param now 当前时间戳
     * @param lastChangeAt 最近一次"待处理"的本地变化时刻；0 = 没有待处理变化
     * @param lastSyncAt 上一轮同步结束时刻；0 = 还没同步过
     * @param lastSyncFailed 上一轮失败 → 按 [Policy.failureRetryMs] 节流重试
     */
    fun evaluate(
        enabled: Boolean,
        now: Long,
        lastChangeAt: Long,
        lastSyncAt: Long,
        policy: Policy = Policy(),
        lastSyncFailed: Boolean = false,
    ): Decision {
        if (!enabled) return wait(policy.idleMs)

        // 变化是否还没被"这一轮同步"消费：同步结束时 lastSyncAt 会晚于它
        val pendingChange = lastChangeAt > 0L && lastChangeAt > lastSyncAt
        if (pendingChange) {
            val sinceChange = now - lastChangeAt
            if (sinceChange < policy.debounceMs) return wait(policy.debounceMs - sinceChange)
            if (lastSyncAt > 0L) {
                val sinceSync = now - lastSyncAt
                // 静默窗口：这段里的"变化"大概率是同步自己写库的回声（旧实现靠指纹没变识别）
                if (sinceSync < policy.quietMs) return wait(policy.quietMs - sinceSync)
                // 上一轮失败：给网络/服务端恢复时间，不要每 5 秒重试一次
                if (lastSyncFailed && sinceSync < policy.failureRetryMs) {
                    return wait(policy.failureRetryMs - sinceSync)
                }
                // 写库很频繁（聊天/长任务）时的限速：自动同步最快 [Policy.minIntervalMs] 一轮
                if (sinceSync < policy.minIntervalMs) return wait(policy.minIntervalMs - sinceSync)
            }
            return Decision(sync = true, waitMs = 0L)
        }

        // 没有待处理变化：安全网兜底（没有 DB 事件的文本类 / 漏掉的事件 / 另一台设备的改动）
        if (lastSyncAt <= 0L) return wait(policy.safetyNetMs)
        val sinceSync = now - lastSyncAt
        if (sinceSync >= policy.safetyNetMs) return Decision(sync = true, waitMs = 0L)
        return wait(policy.safetyNetMs - sinceSync)
    }

    /** 布尔版（测试/阅读更直白）：现在该不该跑一轮自动同步。参数含义同 [evaluate]。 */
    fun shouldSync(
        enabled: Boolean,
        now: Long,
        lastChangeAt: Long,
        lastSyncAt: Long,
        policy: Policy = Policy(),
        lastSyncFailed: Boolean = false,
    ): Boolean = evaluate(enabled, now, lastChangeAt, lastSyncAt, policy, lastSyncFailed).sync
}

/** 云端聊天备份：单条工具输出 / 普通消息的字符上限（存储瘦身，2026-10-25）。 */
private const val CLOUD_BACKUP_TOOL_CONTENT_CHARS = 2_000
private const val CLOUD_BACKUP_TEXT_CONTENT_CHARS = 6_000

/** Full-fidelity representation used for conversation backup and restore. */
private fun com.mobileagent.data.db.MessageEntity.toCloudJson(json: Json): JsonObject =
    buildJsonObject {
        put("role", role)
        // R4-P1：本地错误/提示行可能夹着供应商原始异常（含 Key）。上传前与落库同口径脱敏；
        // 正常 assistant/tool 消息早已在写库时脱敏，这里只兜底 ERROR/NOTICE。
        // 聊天备份按用户要求：永久有效、正常上传；不做内容截断（旧瘦身方案已回滚）。
        put(
            "content",
            if (role == "error" || role == "notice") {
                com.mobileagent.util.SensitiveRedactor.redact(content).orEmpty()
            } else {
                content
            },
        )
        put("created_at", createdAt)
        toolCallsJson?.let { raw ->
            runCatching { put("tool_calls", json.parseToJsonElement(raw)) }
        }
        toolCallId?.let { put("tool_call_id", it) }
        toolName?.let { put("tool_name", it) }
        toolOk?.let { put("tool_ok", it) }
        elapsedMs?.let { put("elapsed_ms", it) }
        promptTokens?.let { put("prompt_tokens", it) }
        completionTokens?.let { put("completion_tokens", it) }
        cachedTokens?.let { put("cached_tokens", it) }
        modelId?.let { put("model_id", it) }
        thinking?.let { put("thinking", it) }
        attachmentsJson?.let { put("attachments", it) }
    }

/** 云同步的纯逻辑（可单测）：rev 记录编解码、键位、冲突副本命名、内容归一化哈希。 */
object CloudSyncRules {

    /**
     * 启动同步判定：开着任一类云同步 + 已登录 + 当前没在同步 → 该强制跑一轮。
     * 抽成纯函数便于单测。
     */
    fun shouldLaunchSync(anyEnabled: Boolean, loggedIn: Boolean, busy: Boolean): Boolean =
        anyEnabled && loggedIn && !busy

    /**
     * 云同步是否可以发起（2026-10-28：云同步是会员专属，服务端 `cloud_sync` min_plan=pro）。
     *
     * 纯函数便于单测：**非会员即使已登录、开关全开，也不允许进入任何同步路径**
     * （手动/启动/自动）。真正的硬锁在服务端；客户端这层只避免无意义请求与 403 噪音。
     */
    fun shouldRunCloudSync(entitled: Boolean, loggedIn: Boolean): Boolean = entitled && loggedIn

    /** 会员失效时是否要强制关掉本地云同步开关。 */
    fun shouldRevokeSwitches(entitled: Boolean, anySwitchOn: Boolean): Boolean = !entitled && anySwitchOn

    /**
     * 会员状态恢复（false → true）时是否补一次同步。
     *
     * 只认"由不可用变可用"：避免快照每次刷新（每 5 分钟）都触发一轮同步。
     */
    fun shouldRetryOnMembershipChange(previousAllowed: Boolean, currentAllowed: Boolean): Boolean =
        currentAllowed && !previousAllowed

    /** Wave1-C：增量拉的"全量兜底"窗口。超过这个时长没做全量，就强制全量一轮。 */
    const val FULL_RESYNC_MS = 24 * 60 * 60 * 1000L

    /**
     * 会话快照提交时的 expectedRev（服务端 CAS）。纯函数，可单测。
     *
     * R4-P0：cloudId 被换新（双方修改保留本地分支 / 云端已删但本地改过 / 老账本升级）时，
     * 新 id 在云端不存在，currentRev=0，必须提交 0；否则 409 会**永久**失败（下一轮仍拿旧 rev）。
     * 未换新 id 时：优先用本轮页面里的 remote.rev；增量拉没返回该条（云端未变）时用 lastRev；
     * 全新会话（lastRev=-1）用 0。
     */
    fun expectedRevForSync(cloudIdReassigned: Boolean, remoteRev: Int?, lastRev: Int): Int {
        if (cloudIdReassigned) return 0
        if (remoteRev != null) return remoteRev
        return lastRev.coerceAtLeast(0)
    }

    /**
     * 增量拉时，哪些"已同步条目"需要上行（0.1.68 回归修复的核心纯逻辑）。
     *
     * 背景：增量 pull 的 page 只包含"云端变化过"的条目；不能据此推断"本地没改"。
     * 判定条件（三者同时满足才推）：
     * 1) 该 key 不在本页（云端这一轮没变；真变了会走 page 里的冲突/合并逻辑）；
     * 2) tracked 里有记录（已同步过；新条目由常规第 2 步负责）；
     * 3) 本地内容归一化 hash != tracked.hash（确实改过）。
     *
     * 云端没变 ⇒ tracked.rev 就是服务端当前 rev，push 时可直接做 CAS，不会误覆盖别的设备。
     */
    fun pendingIncrementalPushes(
        kind: String,
        local: Map<String, String>,
        tracked: Map<String, Tracked>,
        cloudKeys: Set<String>,
    ): List<String> {
        val out = ArrayList<String>()
        for ((key, content) in local) {
            if (key in cloudKeys) continue
            val t = tracked[key] ?: continue
            if (canonicalHash(kind, content) != t.hash) out += key
        }
        out.sort()
        return out
    }

    /**
     * 是否可以用 since 做增量拉：
     * - 必须有上次 pull 返回的 server_time；
     * - 必须已经有过一次成功全量（lastFullAt>0），否则没有"基线"；
     * - 距上次全量不超过 [fullResyncMs]（默认 24h），兼顾流量与"增量看不到删除/重建"的风险。
     */
    fun shouldUseSince(
        since: String?,
        lastFullAt: Long,
        now: Long,
        fullResyncMs: Long = FULL_RESYNC_MS,
    ): Boolean {
        if (since.isNullOrBlank()) return false
        if (lastFullAt <= 0L) return false
        if (now < lastFullAt) return false
        return now - lastFullAt <= fullResyncMs
    }

    data class Tracked(val rev: Int, val hash: String)

    fun encodeTracked(m: Map<String, Tracked>): String =
        m.entries.sortedBy { it.key }.joinToString("\n") { it.key + "\t" + it.value.rev + "\t" + it.value.hash }

    fun decodeTracked(raw: String?): MutableMap<String, Tracked> {
        val out = mutableMapOf<String, Tracked>()
        raw?.lineSequence()?.forEach { line ->
            val parts = line.split('\t')
            if (parts.size >= 3) {
                val rev = parts[1].toIntOrNull() ?: return@forEach
                out[parts[0]] = Tracked(rev, parts[2])
            }
        }
        return out
    }

    /** 技能条目 key（跨设备稳定：由名字推导）。 */
    fun skillKey(name: String): String = "skills/" + AgentFolders.safeName(name) + "/SKILL.md"

    /**
     * MCP 条目 key。服务端对 mcp key 有 ASCII 正则（^mcp/[A-Za-z0-9._-/]{1,64}$），
     * 中文名必须转写——所以这里把非 ASCII 字符换成 `_`（同名冲突极少见，接受）。
     */
    fun mcpKey(name: String): String {
        val ascii = name.trim().map { ch ->
            if (ch.code in 0x21..0x7e && ch !in "/\\") ch else '_'
        }.joinToString("").trim('.').take(56).ifBlank { "unnamed" }
        return "mcp/$ascii/server.json"
    }

    /** 服务端 mcp key 的合法性（防注入/越界）。 */
    fun isSafeMcpKey(key: String): Boolean =
        Regex("^mcp/[A-Za-z0-9._\\-/]{1,64}$").matches(key) && !key.contains("..")

    /** 记忆文件 key 的合法性：`experience|notes/<文件名>.md`，不允许目录跳转。 */
    fun isSafeMemoryKey(key: String): Boolean {
        val parts = key.split('/')
        if (parts.size != 2) return false
        if (parts[0] != "experience" && parts[0] != "notes") return false
        val name = parts[1]
        return name.isNotBlank() && name.endsWith(".md") &&
            !name.contains("..") && !name.contains('\\') && !name.startsWith(".")
    }

    /** 冲突副本的 key（主条目保留云端版本，本地版本挪到副本名下）。 */
    fun conflictKey(kind: String, key: String, timeMillis: Long): String? = when (kind) {
        "skills" -> {
            val name = key.removePrefix("skills/").removeSuffix("/SKILL.md")
            if (name.isBlank()) null
            else "skills/" + AgentFolders.safeName(name + CONF_SUFFIX_SHORT + stamp(timeMillis)) + "/SKILL.md"
        }

        "experience", "notes" -> {
            val dir = key.substringBefore('/')
            val file = key.substringAfter('/').removeSuffix(".md")
            if (dir.isBlank() || file.isBlank()) null
            else "$dir/$file" + CONF_SUFFIX_SHORT + stamp(timeMillis) + ".md"
        }

        // MCP 不做副本（配置冲突以云端为准即可，避免"同一服务两份配置"的混乱）
        else -> null
    }

    /**
     * 构造冲突副本的内容：技能改名（正文不变，**解析后重建 JSON**——字符串替换在名字含引号/转义时会失手）；
     * 记忆文件只改文件名、内容照抄。
     */
    fun buildConflictContent(kind: String, key: String, conflictKey: String?, localContentJson: String): String? {
        return when (kind) {
            "skills" -> {
                val newName = conflictKey?.removePrefix("skills/")?.removeSuffix("/SKILL.md").orEmpty()
                val root = runCatching {
                    Json.parseToJsonElement(localContentJson) as? JsonObject
                }.getOrNull()
                if (newName.isBlank() || root == null) {
                    null
                } else {
                    buildJsonObject {
                        put("name", newName)
                        put("description", (root["description"] as? JsonPrimitive)?.content.orEmpty())
                        put("content", (root["content"] as? JsonPrimitive)?.content.orEmpty())
                    }.toString()
                }
            }

            "experience", "notes" -> localContentJson
            else -> null
        }
    }

    private fun stamp(ms: Long): String =
        SimpleDateFormat("MMdd-HHmm", Locale.CHINA).format(Date(ms))

    private const val CONF_SUFFIX_SHORT = ".conflict-"

    // ---------- 对话同步的键位与决策（纯逻辑，可单测） ----------

    /** 对话元数据 key：`conv_<数字>` → 数字；其他形态返回 null。 */
    fun convIdFromMetaKey(key: String): Long? =
        if (key.startsWith("conv_")) key.removePrefix("conv_").toLongOrNull() else null

    /** Legacy blocks and immutable snapshot blocks both keep a numeric conversation id. */
    fun convIdFromBlockKey(key: String): Long? =
        Regex("^conv_([0-9]+)(?:_s[a-f0-9]{64})?_b[1-9][0-9]*$")
            .matchEntire(key)?.groupValues?.get(1)?.toLongOrNull()

    /** 消息块序号（排序用：避免字符串序把 b10 排在 b2 前面）。 */
    fun convBlockSeq(key: String): Int =
        key.substringAfterLast("_b").toIntOrNull() ?: 0

    fun conversationHash(title: String, messages: List<com.mobileagent.data.db.MessageEntity>): String =
        BuiltinRevision.hash(buildJsonObject {
            put("title", title)
            put("messages", JsonArray(messages.map { it.toCloudJson(Json) }))
        }.toString())

    /** Only read the metadata's committed snapshot; staged/obsolete blocks are invisible. */
    fun committedBlocks(metaJson: String, blocks: List<KaiAccountClient.SyncItem>): List<KaiAccountClient.SyncItem> {
        val meta = Json.parseToJsonElement(metaJson) as? JsonObject ?: error("对话元数据异常")
        val snapshot = (meta["snapshot_id"] as? JsonPrimitive)?.content.orEmpty()
        val selected = blocks.filter {
            !it.deleted && if (snapshot.isNotBlank()) it.key.contains("_s${snapshot}_b")
            else Regex("^conv_[0-9]+_b[1-9][0-9]*$").matches(it.key)
        }.sortedBy { convBlockSeq(it.key) }
        val expectedBlocks = (meta["block_count"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (snapshot.isNotBlank()) {
            check(snapshot.matches(Regex("[a-f0-9]{64}")) && expectedBlocks == selected.size) {
                "对话消息块尚未完整，请稍后重试"
            }
        }
        check(selected.map { convBlockSeq(it.key) } == (1..selected.size).toList()) {
            "对话消息块不连续，请稍后重试"
        }
        return selected
    }

    /** 云端元数据里的消息条数（解析不出算 0）。 */
    fun convCount(contentJson: String): Int {
        val root = runCatching { Json.parseToJsonElement(contentJson) as? JsonObject }.getOrNull()
        return ((root?.get("count") as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt()
    }

    /** 云端元数据里的标题（空则给个兜底名）。 */
    fun convTitle(contentJson: String): String {
        val root = runCatching { Json.parseToJsonElement(contentJson) as? JsonObject }.getOrNull()
        return (root?.get("title") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: "对话"
    }

    fun snapshotId(contentJson: String): String {
        val root = runCatching { Json.parseToJsonElement(contentJson) as? JsonObject }.getOrNull()
        return (root?.get("snapshot_id") as? JsonPrimitive)?.content.orEmpty()
    }

    /**
     * 本机会话要不要"认领"同号云端记录（= 判定"这是同一条对话的延续"还是"编号恰好撞车"）。
     *
     * 为什么需要（真机踩到的数据风险）：老实现默认 `云端 id = 本地 id`，但**新装机的第一个
     * 会话也是 id 1**——如果云端正好有旧的 conv_1（内容完全不同），上传会把它整个覆盖掉。
     * 条数一致不足以证明同一会话；必须已核对完整内容 hash，缺失时不认领。
     *
     * @return >0 = 认领该 id；0 = 需要分配新 id（键不存在 / 键是刚打的墓碑 / 条数不符 / 空会话）
     */
    fun decideCloudId(
        localId: Long,
        localCount: Int,
        cloudCountForKey: Int?,
        keyTombstoned: Boolean,
        localHash: String? = null,
        cloudHash: String? = null,
    ): Long {
        if (keyTombstoned) return 0
        if (localCount <= 0) return 0
        if (cloudCountForKey == null) return 0
        return if (cloudCountForKey == localCount && !localHash.isNullOrBlank() && localHash == cloudHash) localId else 0
    }

    /**
     * 内容归一化哈希：**只看语义字段**（不看 JSON 的键序/空白），
     * 这样"本机生成的 JSON"与"服务端存回后序列化的 JSON"判定为同一内容。
     */
    fun canonicalHash(kind: String, contentJson: String): String {
        val root = runCatching { Json.parseToJsonElement(contentJson) as? JsonObject }.getOrNull()
        val text = when (kind) {
            "skills" -> {
                val name = (root?.get("name") as? JsonPrimitive)?.content.orEmpty()
                val desc = (root?.get("description") as? JsonPrimitive)?.content.orEmpty()
                val body = (root?.get("content") as? JsonPrimitive)?.content.orEmpty()
                "$name\n$desc\n$body"
            }

            "experience", "notes" -> (root?.get("text") as? JsonPrimitive)?.content.orEmpty()

            "mcp" -> {
                val name = (root?.get("name") as? JsonPrimitive)?.content.orEmpty()
                val url = (root?.get("url") as? JsonPrimitive)?.content.orEmpty()
                val enabled = (root?.get("enabled") as? JsonPrimitive)?.content.orEmpty()
                val allowPrivate = (root?.get("allowPrivate") as? JsonPrimitive)?.content.orEmpty()
                val headers = (root?.get("headers") as? JsonObject)
                    ?.entries?.sortedBy { it.key }
                    ?.joinToString("&") { it.key + "=" + (it.value as? JsonPrimitive)?.content.orEmpty() }
                    .orEmpty()
                "$name\n$url\n$enabled\n$allowPrivate\n$headers"
            }

            else -> contentJson // 未知 kind：退化为原文哈希（保守）
        }
        return BuiltinRevision.hash(text)
    }
}
