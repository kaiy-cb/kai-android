package com.mobileagent.data.repo

import android.content.Context
import android.provider.Settings
import com.mobileagent.BuildConfig
import com.mobileagent.agent.SystemPrompt
import com.mobileagent.data.db.SkillDao
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.remote.PromptLevelRules
import com.mobileagent.mcp.McpPresets
import com.mobileagent.security.KeystoreStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 云端内容同步（二期，用户要求）：内置技能 / MCP 预设 / 提示词规则不再随 APK 分发，
 * 登录成功后从服务器下发到本地；服务器增删改 → 用户下次心跳/登录自动同步。
 *
 * 为什么这么设计（用户原话：拆包就能得到的内容不能放安装包）：
 * - 内容（技能包 tar.gz）只在登录后经 `/api/kai/content` 系列接口下发，逆向拿包也拿不到；
 * - 版本号由心跳（/api/kai/me）带回，只在版本变化时才下载，日常零流量；
 * - 提示词走 B 方案：base_rules 非空且长度合理 → 整套替换内置规则正文，异常 → 回退内置。
 *
 * 纪律（与内置技能时代一脉相承）：
 * - **算法先校验后落盘**：sha256 不匹配宁旧不错，直接丢弃这一次的结果；
 * - **用户改过的不覆盖、删过的不复活**（复用 [BuiltinRevision] 的哈希判定）；
 * - **服务器删掉的会退休**：曾被我们装过、内容未被用户改过的 → 删文件夹 + 删索引；
 *   用户改过的保留（从此算用户自己的东西）——服务器增删能同步，用户的劳动不被抹掉。
 * - 下载失败/网络错误一律静默：本地现有内容照常可用，下个心跳再试。
 */
@Singleton
class ContentSyncRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: KaiAccountClient,
    private val skillDao: SkillDao,
    private val skillStore: SkillStore,
    /** 云端提示词落盘前加密（与 API Key 同级；拆包/备份拿不到明文规则）。 */
    private val keystore: KeystoreStore,
    /**
     * 会员权益（2026-10-28）：`agent_pack_pro` 只对会员下发。
     *
     * 用 [dagger.Lazy] 注入而不是直接依赖：`KaiAccountRepository` 依赖本类、本类依赖
     * `EntitlementRepository`、后者又依赖 `KaiAccountRepository` —— 直接注入会成环。
     * Lazy 把"取实例"推迟到真正同步时（那时整张图早已构建完），依赖环被打断。
     */
    private val entitlements: dagger.Lazy<EntitlementRepository>,
) {

    private val prefs = context.getSharedPreferences(AgentFolders.PREFS_CONTENT_SYNC, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val syncMutex = Mutex()

    /**
     * 上一次看到的会员可用状态（null = 还没判断过）。
     * 用途：用户刚开通/续费会员时解除 403 冷却，不用等满 1 小时才拉到 pro 内容。
     */
    @Volatile
    private var lastMemberState: Boolean? = null

    init {
        // 云端内容包（工具说明书/智能体提示词/领域正文）加密缓存：启动即装载，
        // 保证首个工具调用前就已可用；没有缓存（首装/未登录/清过数据）→ 走内置短兜底。
        CloudPackStore.installJson(readSecret(KEY_AGENTPACK_JSON))
        // 会员 pro 包（overlay）：只有会员的缓存里才会有；非会员/退出后已被清掉。
        CloudPackStore.installProJson(readSecret(KEY_AGENTPACK_PRO_JSON))
        // 云端每档执行策略（prompt_pack v45 level_rules）：启动即装载，SystemPrompt 按档读取；
        // 没有缓存（老客户端/未登录）→ 空 map，回退本地文案。
        PromptLevelRules.install(readSecret(KEY_PROMPT_LEVEL_RULES))
    }

    /** MCP 预设的响应式视图（首次启动读本地缓存；登录同步后刷新）。 */
    private val _mcpPresets = MutableStateFlow(loadPresetsFromPrefs())
    val mcpPresets: StateFlow<List<McpPresets.Preset>> = _mcpPresets

    /**
     * 云端完整提示词是否已就绪（界面门禁用：未就绪时不允许开始任务）。
     * 初始化时读一次加密缓存；每次提示词同步成功后更新。
     */
    private val _promptReady = MutableStateFlow(
        // 验收用：-PkaiSimulatePromptGate=true 时可强制「未就绪」，用来真机验证门禁横幅与发送拦截（默认 false）。
        PromptGateState.ready(
            simulateNotReady = com.mobileagent.BuildConfig.SIMULATE_PROMPT_GATE_NOT_READY,
            cloudRulesUsable = SystemPrompt.isUsableCloudRules(readSecret(KEY_PROMPT_BASE)),
            // 开源版没有后端：直接放行，SystemPrompt 走本地兜底正文。
            serverConfigured = com.mobileagent.data.remote.KaiServerConfig.isConfigured,
        ),
    )
    val promptReady: StateFlow<Boolean> = _promptReady

    /** 正在下载云端内容（提示词/技能包/MCP 预设）：顶部"正在同步云端数据…"用。 */
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing

    /**
     * 按心跳带回的版本号做增量同步（登录后与每 60 秒心跳时调用）。
     * 三个内容各自独立 try：一个失败不影响另一个；全程静默，失败下轮再试。
     * @return 是否真的同步了新内容（debug/测试用）
     */
    suspend fun syncIfNeeded(
        token: String,
        content: KaiAccountClient.ContentVersions,
        /**
         * true = 排队等上一轮同步跑完（登录后的全屏门禁用：后台心跳可能正在同步同一批内容）。
         * 心跳/后台同步用默认 false：抢不到锁就跳过，不排队堆积。
         */
        joinInFlight: Boolean = false,
    ): Boolean {
        if (joinInFlight) {
            // 排队等也要有上限：上一轮若卡在慢网络上，门禁不能无限等（真机反馈的"一直加载"）
            val locked = withTimeoutOrNull(20_000) {
                syncMutex.lock()
                true
            } ?: false
            if (!locked) return false
        } else if (!syncMutex.tryLock()) {
            return false // 上一轮还没跑完：跳过本轮
        }
        // 只在"确实有版本差异要下载"时亮同步提示（心跳每 60 秒都会调，不能每次都闪）
        val downloading = content.skillsBundle > prefs.getInt(KEY_SKILLS_VERSION, 0) ||
            content.promptPack > prefs.getInt(KEY_PROMPT_VERSION, -1) ||
            content.mcpPresets > prefs.getInt(KEY_MCP_VERSION, -1)
        if (downloading) _syncing.value = true
        try {
            var changed = false
            // 失败退避（审计 P1-7/P1-18）：内容下载失败以前每 60 秒心跳重试一次，
            // 传错包/服务器慢时会把全量设备变成重试风暴。现在指数退避（1→5→15→60 分钟封顶）。
            changed = runWithBackoff("skills") { syncSkills(token, content.skillsBundle) } || changed
            changed = runWithBackoff("prompt") { syncPromptPack(token, content.promptPack) } || changed
            changed = runWithBackoff("mcp") { syncMcpPresets(token, content.mcpPresets) } || changed
            // 内容包没有心跳版本号（一个文件里装三类内容）：按 6 小时 TTL 拉取，版本号由包内 version 判定
            changed = runWithBackoff("agentpack") { syncAgentPack(token) } || changed
            // 2026-11-07 用户拍板：除云同步外全免费 —— pro 内容包对所有登录用户下发（不再看会员）。
            // 服务端自 2026-11-05 起也不再锁 pro 包（assets.pb.js），这里同步去掉客户端会员门槛。
            changed = runWithBackoff("agentpackpro") { syncAgentPackPro(token) } || changed
            return changed
        } finally {
            if (downloading) _syncing.value = false
            syncMutex.unlock()
        }
    }

    // ---------- 读侧（热路径，纯 SharedPreferences 读） ----------

    /** 云端完整提示词（解密后）；无/异常返回 null → 门禁拦住，不允许开始任务。 */
    fun promptBaseRules(): String? {
        // 调试 A/B 用本地覆盖优先（仅 debug 构建；release 下 read() 恒为 null）
        com.mobileagent.debug.PromptTestOverride.read(context)?.let { return it }
        return readSecret(KEY_PROMPT_BASE)?.takeIf { SystemPrompt.isUsableCloudRules(it) }
    }

    /** 云端补充规则（注入在「用户自定义指令」之前）。 */
    fun promptExtraRules(): String? =
        readSecret(KEY_PROMPT_EXTRA)?.trim()?.takeIf { it.isNotEmpty() }

    /** 已安装的技能包版本（debug/测试）。 */
    fun skillsBundleVersion(): Int = prefs.getInt(KEY_SKILLS_VERSION, 0)

    // ---------- 技能包 ----------

    private suspend fun syncSkills(token: String, serverVersion: Int): Boolean = withContext(Dispatchers.IO) {
        if (serverVersion <= prefs.getInt(KEY_SKILLS_VERSION, 0)) return@withContext false
        migrateLegacyHashes()

        val manifest = account.fetchSkillsManifest(token).getOrNull() ?: return@withContext false
        if (manifest.version <= prefs.getInt(KEY_SKILLS_VERSION, 0)) return@withContext false

        val workDir = File(context.cacheDir, "kai_content").apply { mkdirs() }
        val bundleFile = File(workDir, "skills_v${manifest.version}.bundle")
        account.downloadSkillsBundleTo(token, bundleFile, deviceId(), BuildConfig.VERSION_NAME)
            .getOrElse { return@withContext false }
        if (!bundleFile.isFile || bundleFile.length() <= 0L) return@withContext false

        // 算法先校验后落盘：sha256 不匹配 = 传输损坏或被动过手脚，宁旧不错
        if (manifest.sha256.isNotBlank()) {
            val actual = ContentSyncRules.sha256HexOfFile(bundleFile)
            if (!actual.equals(manifest.sha256, ignoreCase = true)) {
                bundleFile.delete()
                return@withContext false
            }
        }

        val incoming = File(workDir, "incoming_v${manifest.version}")
        if (incoming.exists()) incoming.deleteRecursively()
        incoming.mkdirs()
        // 按魔数识别 zip / tar.gz（用户可能直接传自己压缩的 zip——见 BundleExtractor 注记）
        val extracted = runCatching {
            com.mobileagent.util.BundleExtractor.extract(bundleFile, incoming)
        }.getOrNull()
        if (extracted == null || extracted.files <= 0) {
            incoming.deleteRecursively()
            bundleFile.delete()
            return@withContext false
        }

        val result = applyBundle(incoming, manifest.version)

        incoming.deleteRecursively()
        bundleFile.delete()
        result
    }

    /** 把解包出来的技能目录并入本地（返回是否发生修改）。抽出便于以后单测。 */
    private suspend fun applyBundle(incoming: File, newVersion: Int): Boolean {
        val oldManaged = prefs.getStringSet(KEY_SKILLS_MANAGED, emptySet()).orEmpty()
        val hashes = BuiltinRevision.decodeHashes(prefs.getString(KEY_SKILLS_HASHES, null))
        val rows = skillDao.listAll().associateBy { it.name.lowercase() }
        val root = AgentFolders.skillsRoot(context)
        val bundleNames = linkedSetOf<String>()
        val now = System.currentTimeMillis()
        var changed = false
        var idx = 0

        // 找技能目录：不要求固定布局（用户自己压的 zip 可能是 技能A/SKILL.md，
        // 也可能是把 skills/ 文件夹整个压进去——findSkillDirs 都能认出来）
        ContentSyncRules.findSkillDirs(incoming).forEach dirLoop@{ dir ->
            val md = File(dir, AgentFolders.SKILL_FILE)
            if (!md.isFile) return@dirLoop
            val text = runCatching { md.readText() }.getOrNull() ?: return@dirLoop
            val (name, description, body) = SkillRepository.parseSkillBlock(text) ?: return@dirLoop
            val key = name.lowercase()
            bundleNames.add(key)
            val row = rows[key]
            val newHash = BuiltinRevision.hash(body)
            val action = BuiltinRevision.decide(
                hasRow = row != null,
                rowIsBuiltin = row?.builtin == true,
                lastInstalledHash = hashes[name],
                currentHash = row?.let { BuiltinRevision.hash(it.content) },
                newHash = newHash,
            )
            when (action) {
                BuiltinRevision.Action.INSERT, BuiltinRevision.Action.REFRESH -> {
                    // 整目录搬运（带 references/ 这类附带文件）；旧目录先清掉再拷
                    val target = File(root, AgentFolders.safeName(name))
                    val ok = runCatching {
                        if (target.exists()) target.deleteRecursively()
                        dir.copyRecursively(target, overwrite = true)
                        true
                    }.getOrDefault(false)
                    if (!ok) return@dirLoop
                    val entity = SkillEntity(
                        name = name,
                        description = description,
                        content = body,
                        enabled = row?.enabled ?: true,
                        builtin = true,
                        createdAt = row?.createdAt ?: (now + idx),
                    )
                    if (row == null) skillDao.insert(entity) else skillDao.update(entity.copy(id = row.id))
                    hashes[name] = newHash
                    changed = true
                    idx++
                }

                BuiltinRevision.Action.UP_TO_DATE -> {
                    hashes[name] = newHash
                    // SKILL.md 没变≠目录没变（2026-11-18 实测盲区：只往 references/ 加新文件
                    // 时 SKILL.md 哈希不变 → UP_TO_DATE 不拷目录 → 附属文件永远到不了手机，
                    // packer-signatures.md 就卡在这）。补齐缺失文件；已存在的一律不动
                    //（含用户可能改过的），用 backfillMissingFiles——copyRecursively(overwrite=false)
                    // 遇已存在文件整体抛异常，实测一个文件都补不上。
                    val target = File(root, AgentFolders.safeName(name))
                    ContentSyncRules.backfillMissingFiles(dir, target)
                }
                // 用户改过 / 用户删过：都不动（删过的不复活是既有承诺）
                BuiltinRevision.Action.SKIP_EDITED, BuiltinRevision.Action.SKIP_DELETED -> Unit
            }
        }

        // 退休：曾被我们装过、这次包里去掉了
        val retired = oldManaged - bundleNames
        retired.forEach { key ->
            val row = rows[key]
            if (row == null) return@forEach // 用户早已删掉：不处理
            val lastHash = hashes[row.name] ?: return@forEach // 无安装记录（老机制的资产技能）：保守不动
            val currentHash = BuiltinRevision.hash(row.content)
            if (row.builtin && currentHash == lastHash) {
                skillDao.delete(row.id)
                skillStore.delete(row.name)
                hashes.remove(row.name)
                changed = true
            }
            // 用户改过的：保留，从此不再算"我们的"（去掉管理权，避免每轮重试）
        }

        prefs.edit()
            .putInt(KEY_SKILLS_VERSION, newVersion)
            .putStringSet(KEY_SKILLS_MANAGED, bundleNames)
            .putString(KEY_SKILLS_HASHES, BuiltinRevision.encodeHashes(hashes))
            .apply()
        return changed
    }

    /**
     * 老机制的哈希表迁移（一次性）：原「内置技能」的 13 条在旧 prefs 里记过哈希，
     * 迁进来后续版本才能正确区分「用户改过的」与「没改过的」。
     */
    private fun migrateLegacyHashes() {
        if (prefs.getBoolean(KEY_MIGRATED, false)) return
        val legacy = context.getSharedPreferences("builtin_skills", Context.MODE_PRIVATE)
            .getString("content_hashes", null)
        val merged = BuiltinRevision.decodeHashes(legacy)
        merged.putAll(BuiltinRevision.decodeHashes(prefs.getString(KEY_SKILLS_HASHES, null)))
        prefs.edit()
            .putString(KEY_SKILLS_HASHES, BuiltinRevision.encodeHashes(merged))
            .putBoolean(KEY_MIGRATED, true)
            .apply()
    }

    // ---------- 退出登录 / 封禁：清空云端下发内容 ----------

    /**
     * 清掉云端下发的全部内容缓存（提示词、MCP 预设、版本指针）。
     *
     * 2026-10-27 安全整改（P0-S4）：旧实现退出登录只清账号 prefs，提示词与业务文案
     * 仍然留在本地 —— **登录一次就能终身离线使用**，封禁也只能挡住云端接口。
     * 商业化产品必须做到"账号失效 = 内容失效"。
     *
     * 注意：用户自己装的技能文件（files/skills）**不清**，那属于用户资产；
     * 云端下发的提示词/预设才是要收回的授权内容。
     */
    fun clearCloudContent() {
        runCatching {
            prefs.edit().clear().apply()
            _promptReady.value = false
            _mcpPresets.value = emptyList()
            // 内容包（工具说明书/提示词/领域正文）同样是授权内容：退出登录即失效，
            // 之后退回内置短兜底（不阻断本地已装技能与用户自己的文件）。
            // 2026-10-28：会员 pro overlay 也随账号失效（CloudPackStore.clear 会一起清）。
            CloudPackStore.clear()
            PromptLevelRules.clear()
            lastMemberState = null
        }
    }

    // ---------- 提示词包（B 方案） ----------

    private suspend fun syncPromptPack(token: String, serverVersion: Int): Boolean = withContext(Dispatchers.IO) {
        val stored = prefs.getInt(KEY_PROMPT_VERSION, -1)
        // 版本没变也可能需要重下：
        // ① 旧版客户端存的是**明文**（升级后必须迁移成加密缓存）；
        // ② 缓存丢失/损坏（用户清过数据、解密失败）——不重下就永远卡在门禁。
        val cachedUsable = SystemPrompt.isUsableCloudRules(readSecret(KEY_PROMPT_BASE))
        val cachedEncrypted = isEncrypted(KEY_PROMPT_BASE)
        // 2026-10-28 v45：老客户端缓存过同版本 base 但没有 level_rules → 必须再拉一次
        // （空 map 也会写成 "{}" 作为"已拉过"标记，旧服务端不会因此每轮重拉）。
        val cachedLevelRules = readSecret(KEY_PROMPT_LEVEL_RULES) != null
        if (serverVersion == stored && cachedUsable && cachedEncrypted && cachedLevelRules) {
            return@withContext false
        }

        // 服务器停用/清空 → 清掉云端提示词；本地不再有内置正文可回退，门禁会拦住任务
        if (serverVersion <= 0) {
            if (stored > 0 || readSecret(KEY_PROMPT_LEVEL_RULES) != null) {
                prefs.edit()
                    .remove(KEY_PROMPT_BASE)
                    .remove(KEY_PROMPT_EXTRA)
                    .remove(KEY_PROMPT_LEVEL_RULES)
                    .putInt(KEY_PROMPT_VERSION, 0)
                    .apply()
            }
            _promptReady.value = false
            PromptLevelRules.clear()
            return@withContext false
        }

        val pack = account.fetchPromptPack(token).getOrNull() ?: return@withContext false
        if (pack.version < serverVersion) return@withContext false // 拿到的比心跳还旧：下轮再试

        val base = pack.baseRules.trim()
        val extra = pack.extraRules.trim().take(SystemPrompt.MAX_CLOUD_EXTRA_CHARS)
        val usable = SystemPrompt.isUsableCloudRules(base)
        // 每档策略：只认 4 key/≤4000 字；空也编码成 "{}" 落盘（表示"已拉过、本版无策略"）
        val levelJson = PromptLevelRules.encode(pack.levelRules)
        val edit = prefs.edit().putInt(KEY_PROMPT_VERSION, pack.version)
        // 提示词**加密落盘**：拆包/备份拿不到明文规则；长度/章节/契约不合格 → 拒收（宁旧不错）
        if (usable) writeSecret(edit, KEY_PROMPT_BASE, base) else edit.remove(KEY_PROMPT_BASE)
        if (extra.isNotEmpty()) writeSecret(edit, KEY_PROMPT_EXTRA, extra) else edit.remove(KEY_PROMPT_EXTRA)
        writeSecret(edit, KEY_PROMPT_LEVEL_RULES, levelJson)
        edit.apply()
        PromptLevelRules.install(levelJson)
        _promptReady.value = usable
        return@withContext true
    }

    // ---------- MCP 预设 ----------

    private suspend fun syncMcpPresets(token: String, serverVersion: Int): Boolean = withContext(Dispatchers.IO) {
        val stored = prefs.getInt(KEY_MCP_VERSION, -1)
        if (serverVersion == stored) return@withContext false

        if (serverVersion <= 0) {
            if (stored > 0) {
                prefs.edit().remove(KEY_MCP_JSON).putInt(KEY_MCP_VERSION, 0).apply()
                _mcpPresets.value = emptyList()
            }
            return@withContext false
        }

        val payload = account.fetchMcpPresets(token).getOrNull() ?: return@withContext false
        if (payload.version < serverVersion) return@withContext false

        val cleaned = McpPresets.sanitize(
            payload.items.map { McpPresets.Preset(it.name, it.url, it.note) },
        )
        prefs.edit()
            .putInt(KEY_MCP_VERSION, payload.version)
            .putString(
                KEY_MCP_JSON,
                json.encodeToString(
                    ListSerializer(PresetDto.serializer()),
                    cleaned.map { PresetDto(it.name, it.url, it.note) },
                ),
            )
            .apply()
        _mcpPresets.value = cleaned
        return@withContext true
    }

    // ---------- 智能体内容包（工具说明书 / 提示词 / 领域正文） ----------

    /**
     * 拉取云端内容包并加密落盘。没有心跳版本号（一个文件装三类内容），
     * 用 6 小时 TTL + 包内 version 双重判定：TTL 内不重复下载，版本不前进就不重写缓存。
     */
    private suspend fun syncAgentPack(token: String): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val fetchedAt = prefs.getLong(KEY_AGENTPACK_FETCHED_AT, 0L)
        val hasCache = CloudPackStore.isLoaded()
        if (hasCache && now - fetchedAt < AGENTPACK_STALE_MS) return@withContext false

        val raw = account.fetchAgentPack(token).getOrNull() ?: return@withContext false
        val incoming = runCatching { json.decodeFromString(AgentPack.serializer(), raw) }.getOrNull()
            ?: return@withContext false
        if (incoming.version <= 0) return@withContext false
        if (hasCache && incoming.version <= CloudPackStore.loadedVersion()) {
            // 版本没前进：只刷新时间戳，不重写缓存（省 IO，也避免无谓的"同步中"提示）
            prefs.edit().putLong(KEY_AGENTPACK_FETCHED_AT, now).apply()
            return@withContext false
        }
        if (!CloudPackStore.installJson(raw)) return@withContext false
        val edit = prefs.edit().putLong(KEY_AGENTPACK_FETCHED_AT, now)
        writeSecret(edit, KEY_AGENTPACK_JSON, raw)
        edit.apply()
        return@withContext true
    }

    // ---------- 会员专属内容包（agent_pack_pro，2026-10-28） ----------

    /**
     * 拉取会员专业内容包并作为 overlay 安装（契约 §2.4）。
     *
     * 规则：
     * - **非会员一条网络请求都不发**，直接清本地 pro（避免白打服务端、也避免缓存残留越权内容）；
     * - 6 小时 TTL + 包内 version：TTL 内不重复拉，版本不前进只刷新时间戳；
     * - 403（服务端权益硬锁）→ `clearPro()` + **1 小时冷却**，不做指数退避风暴；
     * - 其它网络失败 → 由 [runWithBackoff] 按全局退避处理（下个心跳再试）。
     *
     * @return 是否真的安装/更新了 pro 包
     */
    suspend fun syncAgentPackPro(token: String): Boolean = withContext(Dispatchers.IO) {
        // 2026-11-07 用户拍板：pro 内容包全免费 —— 不再按会员跳过；403 仍按"服务端未开放"处理。
        val now = System.currentTimeMillis()
        val fetchedAt = prefs.getLong(KEY_AGENTPACK_PRO_FETCHED_AT, 0L)
        // 会员身份变了（兑换/续费/换套餐）：上一次 403 的冷却不适用了，立刻解除。
        // 否则用户刚兑换成功，pro 内容还要等最多 1 小时才下发（真机上是不可接受的）。
        val info = runCatching { entitlements.get().membership.value }.getOrNull()
        val forbiddenExpiry = prefs.getString(KEY_AGENTPACK_PRO_403_EXPIRES, null)
        if (!forbiddenExpiry.isNullOrBlank() && info?.planExpires != forbiddenExpiry) {
            prefs.edit()
                .remove(KEY_AGENTPACK_PRO_BLOCKED_UNTIL)
                .remove(KEY_AGENTPACK_PRO_403_EXPIRES)
                .apply()
        }
        val blockedUntil = prefs.getLong(KEY_AGENTPACK_PRO_BLOCKED_UNTIL, 0L)
        if (!AgentPackProRules.shouldFetch(
                hasCache = CloudPackStore.isProLoaded(),
                fetchedAtMs = fetchedAt,
                blockedUntilMs = blockedUntil,
                now = now,
            )
        ) {
            return@withContext false
        }

        val fetched = account.fetchAgentPackPro(token)
        val raw = fetched.getOrNull()
        if (raw == null) {
            if (fetched.exceptionOrNull() is KaiAccountClient.Forbidden) {
                // 服务端说"你不是会员"：立刻收回本地 pro 内容，并进入冷却（契约要求"不发风暴"）
                clearAgentPackProCache()
                prefs.edit()
                    .putLong(KEY_AGENTPACK_PRO_BLOCKED_UNTIL, AgentPackProRules.cooldownUntil(now))
                    .putString(KEY_AGENTPACK_PRO_403_EXPIRES, info?.planExpires.orEmpty())
                    .apply()
                android.util.Log.w(
                    "KAI_MEMBER",
                    "agent_pack_pro forbidden：已清除本地 pro 内容，冷却 " +
                        (AgentPackProRules.FORBIDDEN_COOLDOWN_MS / 60_000) + " 分钟",
                )
            }
            return@withContext false
        }
        val incoming = runCatching { json.decodeFromString(AgentPack.serializer(), raw) }.getOrNull()
            ?: return@withContext false
        if (incoming.version <= 0) return@withContext false

        if (CloudPackStore.isProLoaded() &&
            !AgentPackProRules.isNewerVersion(incoming.version, CloudPackStore.loadedProVersion())
        ) {
            // 版本没前进：只刷新时间戳（省 IO，也避免无谓的"同步中"提示）；服务端已放行 → 清冷却
            prefs.edit()
                .putLong(KEY_AGENTPACK_PRO_FETCHED_AT, now)
                .remove(KEY_AGENTPACK_PRO_BLOCKED_UNTIL)
                .remove(KEY_AGENTPACK_PRO_403_EXPIRES)
                .apply()
            return@withContext false
        }
        if (!CloudPackStore.installProJson(raw)) return@withContext false
        val edit = prefs.edit()
            .putLong(KEY_AGENTPACK_PRO_FETCHED_AT, now)
            .putInt(KEY_AGENTPACK_PRO_VERSION, incoming.version)
            .remove(KEY_AGENTPACK_PRO_BLOCKED_UNTIL)
            .remove(KEY_AGENTPACK_PRO_403_EXPIRES)
        writeSecret(edit, KEY_AGENTPACK_PRO_JSON, raw)
        edit.apply()
        android.util.Log.i("KAI_MEMBER", "agent_pack_pro installed version=" + incoming.version)
        true
    }

    /** 会员状态变化：刚开通/续费 → 解除 403 冷却，下一次心跳立刻能拉到 pro 内容。 */
    private fun noteMembership(member: Boolean) {
        val previous = lastMemberState
        lastMemberState = member
        if (previous == false && member) {
            prefs.edit().remove(KEY_AGENTPACK_PRO_BLOCKED_UNTIL).apply()
        }
    }

    /** 清掉会员 pro 内容（内存 overlay + 加密缓存 + 版本/时间戳）；**不动免费包**。 */
    fun clearAgentPackProCache() {
        CloudPackStore.clearPro()
        prefs.edit()
            .remove(KEY_AGENTPACK_PRO_JSON)
            .remove(KEY_AGENTPACK_PRO_FETCHED_AT)
            .remove(KEY_AGENTPACK_PRO_VERSION)
            .remove(KEY_AGENTPACK_PRO_403_EXPIRES)
            .apply()
    }

    private fun loadPresetsFromPrefs(): List<McpPresets.Preset> {
        val raw = prefs.getString(KEY_MCP_JSON, null) ?: return emptyList()
        val dto = runCatching {
            json.decodeFromString(ListSerializer(PresetDto.serializer()), raw)
        }.getOrDefault(emptyList())
        return McpPresets.sanitize(dto.map { McpPresets.Preset(it.name, it.url, it.note) })
    }

    private fun deviceId(): String = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    }.getOrNull().orEmpty()

    // ---------- 提示词加密缓存（Keystore；本地不落明文） ----------

    private fun isEncrypted(key: String): Boolean =
        prefs.getString(key, null)?.startsWith(ENC_PREFIX) == true

    private fun readSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        // 旧版明文缓存（v2 及以前）：仅用于迁移读取，下次同步成功会被加密版本覆盖
        if (!raw.startsWith(ENC_PREFIX)) return raw
        return runCatching { keystore.decrypt(raw.removePrefix(ENC_PREFIX), PROMPT_AAD) }.getOrNull()
    }

    private fun writeSecret(edit: android.content.SharedPreferences.Editor, key: String, plain: String) {
        val enc = runCatching { keystore.encrypt(plain, PROMPT_AAD) }.getOrNull()
        if (enc != null) edit.putString(key, ENC_PREFIX + enc) else edit.remove(key)
    }

    @Serializable
    private data class PresetDto(val name: String, val url: String, val note: String)

    /**
     * 内容下载的统一入口：失败按指数退避重试，避免心跳每 60 秒重试一次。
     * 返回 false 既可能是"没有新版本"，也可能是"退避中/失败"——调用方只关心 changed。
     */
    private suspend fun runWithBackoff(type: String, action: suspend () -> Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (!ContentSyncBackoff.shouldAttempt(prefs, type, now)) return false
        return try {
            val result = action()
            ContentSyncBackoff.clear(prefs, type)
            result
        } catch (t: Throwable) {
            ContentSyncBackoff.markFailure(prefs, type, now)
            false
        }
    }

    private companion object {
        /** 提示词缓存的加密前缀与 AAD（旧数据没有前缀 = 明文，迁移期兼容读）。 */
        const val ENC_PREFIX = "enc1:"
        const val PROMPT_AAD = "kai_prompt_v1"

        const val KEY_SKILLS_VERSION = "skills_version"
        // 键名与 SkillStore.bundledNames() 共用（见 AgentFolders.KEY_MANAGED_SKILLS）
        const val KEY_SKILLS_MANAGED = AgentFolders.KEY_MANAGED_SKILLS
        const val KEY_SKILLS_HASHES = "skills_hashes"   // BuiltinRevision 编码格式
        const val KEY_MIGRATED = "migrated_legacy_hashes"
        const val KEY_PROMPT_VERSION = "prompt_version"
        const val KEY_PROMPT_BASE = "prompt_base"
        const val KEY_PROMPT_EXTRA = "prompt_extra"
        /**
         * 云端每档执行策略（prompt_pack v45 level_rules）的**加密**缓存：
         * JSON 字符串 `{"fast":"...","standard":"...","expert":"...","auto":"..."}`；
         * `{}` 表示"已拉过、服务端本版没有策略"（避免每轮心跳重复拉取）。
         */
        const val KEY_PROMPT_LEVEL_RULES = "prompt_level_rules_json"
        const val KEY_MCP_VERSION = "mcp_version"
        const val KEY_MCP_JSON = "mcp_json"

        /** 内容包（agent_pack）加密缓存与拉取时间（无心跳版本号，按 TTL + 包内 version 判定）。 */
        const val KEY_AGENTPACK_JSON = "agent_pack_json"
        const val KEY_AGENTPACK_FETCHED_AT = "agent_pack_fetched_at"
        const val AGENTPACK_STALE_MS = 6 * 60 * 60 * 1000L

        /**
         * 会员 pro 内容包（agent_pack_pro）加密缓存（契约 §2.4 规定的键名）。
         * `_version` 用于"版本不前进就不重写缓存"；`_blocked_until` 是 403 冷却截止时间。
         */
        const val KEY_AGENTPACK_PRO_JSON = "agent_pack_pro_json"
        const val KEY_AGENTPACK_PRO_FETCHED_AT = "agent_pack_pro_fetched_at"
        const val KEY_AGENTPACK_PRO_VERSION = "agent_pack_pro_version"
        const val KEY_AGENTPACK_PRO_BLOCKED_UNTIL = "agent_pack_pro_blocked_until"
        /** 403 发生时的会员到期时间：会员身份一变（兑换/续费）就解除冷却。 */
        const val KEY_AGENTPACK_PRO_403_EXPIRES = "agent_pack_pro_403_expires"
    }
}

/** 内容同步的纯逻辑（可单测）。 */
object ContentSyncRules {

    /**
     * 把 src 里的**缺失文件**补进 target（目录照建；已存在的一律不动）。
     *
     * 为什么不用 copyRecursively(overwrite=false)：它遇到任何已存在文件会抛
     * FileAlreadyExistsException **整体失败**而不是跳过（2026-11-18 实测踩坑——
     * UP_TO_DATE 补齐场景下旧文件必然存在，runCatching 吞异常后一个新文件都没补上）。
     */
    fun backfillMissingFiles(src: File, target: File) {
        src.walkTopDown().forEach { f ->
            val rel = f.toRelativeString(src)
            val dst = File(target, rel)
            when {
                f.isDirectory -> dst.mkdirs()
                f.isFile && !dst.exists() -> runCatching {
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst)
                }
                else -> Unit
            }
        }
    }

    /**
     * 从一个已解包的内容包里找出所有**技能目录**（含 SKILL.md 的目录，大小写不敏感）。
     *
     * 兼容用户自己压的包结构（不强制要求特定布局）：
     * - `技能A/SKILL.md`（直接压缩技能文件夹们）→ 找到 `技能A`
     * - `skills/技能A/SKILL.md`（把 skills 文件夹本身一起压了）→ 同样找到 `技能A`
     * - 外层再套几层目录都行——只认"SKILL.md 所在的目录"，附属文件（references/ 等）
     *   跟着技能目录整体搬运。
     * 跳过 macOS 打包垃圾（__MACOSX）与隐藏目录；深度上限防畸形包。
     */
    fun findSkillDirs(root: File): List<File> {
        val out = ArrayList<File>()
        walkForSkillMd(root, depth = 0, out)
        return out.sortedBy { it.path }
    }

    private fun walkForSkillMd(dir: File, depth: Int, out: MutableList<File>) {
        if (depth > MAX_BUNDLE_DEPTH) return
        val children = dir.listFiles() ?: return
        if (children.any { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }) {
            out.add(dir)
            return // 命中技能目录后不再深入（技能内部的附属文件不用继续找）
        }
        children.forEach { child ->
            if (!child.isDirectory) return@forEach
            if (child.name.startsWith(".") || child.name == "__MACOSX") return@forEach
            walkForSkillMd(child, depth + 1, out)
        }
    }

    private const val MAX_BUNDLE_DEPTH = 6

    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256HexOfFile(file: File): String = file.inputStream().use { sha256Hex(it) }

    fun sha256Hex(bytes: ByteArray): String =
        digestToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return digestToString(digest.digest())
    }

    private fun digestToString(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        bytes.forEachIndexed { i, b ->
            val v = b.toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(out)
    }
}

/**
 * 云端内容下载失败的指数退避（纯逻辑部分可单测）。
 *
 * 背景（审计 P1-7/P1-18）：内容版本号变了就下载，失败后下个心跳（60 秒）又重试；
 * 一旦运营传了客户端解不开的包，全量设备会每秒级重试打满服务器。
 */
internal object ContentSyncBackoff {
    private const val BASE_MS = 60_000L
    private const val MAX_MS = 60 * 60_000L
    private const val MAX_DOUBLINGS = 6

    /** 第 failures 次失败后的等待时长：1、2、4… 分钟，60 分钟封顶。 */
    fun delayMs(failures: Int): Long {
        if (failures <= 0) return 0L
        var ms = BASE_MS
        repeat((failures - 1).coerceAtMost(MAX_DOUBLINGS)) { ms = (ms * 2).coerceAtMost(MAX_MS) }
        return ms
    }

    fun shouldAttempt(lastFailureAt: Long, failures: Int, now: Long): Boolean =
        failures <= 0 || lastFailureAt <= 0L || now - lastFailureAt >= delayMs(failures)

    private fun countKey(type: String) = "backoff_${type}_count"
    private fun atKey(type: String) = "backoff_${type}_at"

    fun shouldAttempt(prefs: android.content.SharedPreferences, type: String, now: Long): Boolean =
        shouldAttempt(prefs.getLong(atKey(type), 0L), prefs.getInt(countKey(type), 0), now)

    fun markFailure(prefs: android.content.SharedPreferences, type: String, now: Long) {
        val count = prefs.getInt(countKey(type), 0) + 1
        prefs.edit().putInt(countKey(type), count).putLong(atKey(type), now).apply()
    }

    fun clear(prefs: android.content.SharedPreferences, type: String) {
        prefs.edit().remove(countKey(type)).remove(atKey(type)).apply()
    }
}
