package com.mobileagent.mcp

import android.content.Context
import com.mobileagent.data.db.McpServerDao
import com.mobileagent.data.db.McpServerEntity
import com.mobileagent.data.repo.AgentFolders
import com.mobileagent.data.repo.McpStore
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.tools.RunContextHolder
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Singleton
class McpRepository @Inject constructor(
    private val dao: McpServerDao,
    private val client: McpClient,
    private val json: Json,
    private val store: McpStore,
    @ApplicationContext private val context: Context,
) {

    private companion object {
        /** 一次性迁移标记：老版本 MCP 只存在数据库里，升级后要写成文件夹。 */
        const val KEY_FOLDER_MIGRATED = "folders_migrated_v2"

        /** 失败连击的统计窗口：超过这个时间没再失败就重新计数。 */
        const val FAILURE_WINDOW_MS = 10 * 60_000L
    }

    private val toolListSerializer = ListSerializer(McpToolDef.serializer())

    /** 暴露给模型的工具（已含服务器前缀与提示）。 */
    data class ExposedTool(
        val exposedName: String,
        val serverId: Long,
        val serverName: String,
        val tool: McpToolDef,
    )

    /**
     * 会话级临时启用的服务器（2026-11-10）。
     *
     * 为什么单独存一份而不是把 `enabled` 写回数据库：用户说"这次用它"不等于"以后一直开着"。
     * 只有在 `use_tools mcp:<名字>` 里经过 ApprovalGate 确认后才写入这里；进程重启/新会话即失效。
     */
    private val sessionEnabled = java.util.concurrent.ConcurrentHashMap<Long, MutableSet<String>>()

    private fun sessionKey(conversationId: Long?): Long = conversationId ?: 0L

    fun isSessionEnabled(name: String, conversationId: Long? = null): Boolean =
        sessionEnabled[sessionKey(conversationId)]?.any { it.equals(name, ignoreCase = true) } == true

    fun markSessionEnabled(name: String, conversationId: Long? = null) {
        sessionEnabled.computeIfAbsent(sessionKey(conversationId)) {
            java.util.concurrent.ConcurrentHashMap.newKeySet()
        }.add(name)
    }

    fun servers(): Flow<List<McpServerEntity>> = dao.observeAll()

    suspend fun get(id: Long): McpServerEntity? = dao.getById(id)

    suspend fun add(
        name: String,
        url: String,
        headersJson: String?,
        allowPrivate: Boolean,
    ): Result<Long> = runCatching {
        val cleanName = name.trim().ifBlank { throw IllegalArgumentException("名称不能为空") }
        val cleanUrl = url.trim().ifBlank { throw IllegalArgumentException("地址不能为空") }
        requireHttpUrl(cleanUrl)
        validateHeaders(headersJson)
        val id = dao.insert(
            McpServerEntity(
                name = cleanName,
                url = cleanUrl,
                headersJson = headersJson?.trim()?.takeIf { it.isNotBlank() },
                enabled = true,
                allowPrivate = allowPrivate,
                createdAt = System.currentTimeMillis(),
            ),
        )
        // 同时写一份人工可读的文件：mcp/<名字>/server.json
        store.write(cleanName, cleanUrl, parseHeaders(headersJson), allowPrivate, true)
        // 加完立刻拉一次工具：用户点了「添加」就应该能用，不该再让他去点「同步」
        runCatching { sync(id) }
        id
    }

    suspend fun update(server: McpServerEntity) {
        requireHttpUrl(server.url)
        validateHeaders(server.headersJson)
        dao.update(server)
        store.write(server.name, server.url, parseHeaders(server.headersJson), server.allowPrivate, server.enabled)
    }

    /** 删除服务器：数据库索引 + mcp/<名字>/server.json + 常驻会话一起清理。 */
    suspend fun remove(id: Long) {
        val server = dao.getById(id)
        dao.delete(id)
        server?.let {
            store.delete(it.name)
            client.forget(it.url, parseHeaders(it.headersJson))
        }
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) {
        dao.setEnabled(id, enabled)
        dao.getById(id)?.let {
            store.write(it.name, it.url, parseHeaders(it.headersJson), it.allowPrivate, enabled)
            // 「关闭」= 用户明确说不要再连了，才释放常驻会话；重新打开时会自动重新握手。
            // 注意：任务跑完**不会**走到这里 —— MCP 开着就一直开着（用户要求）。
            if (!enabled) client.forget(it.url, parseHeaders(it.headersJson))
        }
    }


    /** MCP 文件夹的绝对路径（UI 展示给用户，方便手动放/删文件夹）。 */
    suspend fun folderPath(): String = store.rootPath()

    /**
     * MCP 目录 → 数据库（磁盘是真理来源）：
     * - 老版本只写在数据库里的服务器，第一次升级时先写成 mcp/<名字>/server.json（一次性迁移）；
     * - 目录里新增/改动的 → 建/改索引（已缓存的工具列表保留）；目录里没有的 → 从索引里删掉。
     * 目录不可读写时直接放弃，绝不拿空扫描结果去删记录。
     */
    suspend fun syncFromDisk(): Int {
        // 老版本把 MCP 放在共享存储 /sdcard/MobileAgent/mcp：先搬进 App 根目录
        AgentFolders.migrateLegacy(context, AgentFolders.MCP)
        val scan = store.scan()
        if (!scan.available) return 0
        val prefs = context.getSharedPreferences("mcp_folders", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_FOLDER_MIGRATED, false)) {
            val rows = dao.listAll()
            rows.forEach {
                store.write(it.name, it.url, parseHeaders(it.headersJson), it.allowPrivate, it.enabled)
            }
            prefs.edit().putBoolean(KEY_FOLDER_MIGRATED, true).apply()
            if (rows.isNotEmpty()) return rows.size
        }
        val rows = dao.listAll()
        val byName = rows.associateBy { it.name.lowercase() }
        var changed = 0
        val now = System.currentTimeMillis()
        scan.items.forEach { disk ->
            val headersJson = headersToJson(disk.headers)
            val existing = byName[disk.name.lowercase()]
            if (existing == null) {
                dao.insert(
                    McpServerEntity(
                        name = disk.name,
                        url = disk.url,
                        headersJson = headersJson,
                        enabled = disk.enabled,
                        allowPrivate = disk.allowPrivate,
                        createdAt = now + changed,
                    ),
                )
                changed++
            } else if (
                existing.url != disk.url ||
                existing.headersJson != headersJson ||
                existing.allowPrivate != disk.allowPrivate ||
                existing.enabled != disk.enabled
            ) {
                dao.update(
                    existing.copy(
                        url = disk.url,
                        headersJson = headersJson,
                        allowPrivate = disk.allowPrivate,
                        enabled = disk.enabled,
                    ),
                )
                changed++
            }
        }
        val onDisk = scan.items.map { it.name.lowercase() }.toSet()
        rows.filter { it.name.lowercase() !in onDisk }.forEach {
            dao.delete(it.id)
            changed++
        }
        return changed
    }

    /** Map → 数据库里存的 JSON 对象字符串（null 表示没有自定义请求头）。 */
    private fun headersToJson(headers: Map<String, String>): String? {
        if (headers.isEmpty()) return null
        return json.encodeToString(
            JsonObject.serializer(),
            JsonObject(headers.mapValues { JsonPrimitive(it.value) }),
        )
    }

    // ---------- 导入（兼容 mcp.json / Claude Desktop 配置格式） ----------

    data class ImportOutcome(
        val added: List<String>,
        val skipped: List<String>,
        val errors: List<String>,
    )

    /**
     * 解析并批量导入 MCP 配置 JSON（格式支持见 [McpImportParser]）。
     * 导入成功后自动同步一次工具列表。
     */
    suspend fun importJson(raw: String, allowPrivate: Boolean): ImportOutcome {
        val parsed = McpImportParser.parse(json, raw)
        parsed.error?.let { return ImportOutcome(emptyList(), parsed.skipped, listOf(it)) }
        if (parsed.entries.isEmpty()) {
            return ImportOutcome(emptyList(), parsed.skipped, listOf("没有可导入的服务器"))
        }

        val added = ArrayList<String>()
        val errors = ArrayList<String>()
        parsed.entries.forEach { entry ->
            add(entry.name, entry.url, entry.headersJson, allowPrivate).fold(
                onSuccess = { id ->
                    added.add(entry.name)
                    runCatching { sync(id) }
                },
                onFailure = { errors.add("${entry.name}：${it.message}") },
            )
        }
        return ImportOutcome(added, parsed.skipped, errors)
    }

    /** 连接服务器、拉取工具列表并缓存。返回工具数量。 */
    suspend fun sync(id: Long): Result<Int> = runCatching {
        val server = dao.getById(id) ?: throw IllegalArgumentException("服务器不存在")
        val headers = parseHeaders(server.headersJson)
        val result = client.connect(server.url, headers, server.allowPrivate).getOrThrow()
        val now = System.currentTimeMillis()
        dao.update(
            server.copy(
                toolsJson = json.encodeToString(toolListSerializer, result.tools),
                toolCount = result.tools.size,
                statusText = "已连接：${result.serverName ?: "MCP 服务器"}（${result.tools.size} 个工具）",
                lastSyncAt = now,
            ),
        )
        result.tools.size
    }

    /**
     * 自动补同步：把"该连还没连"的服务器拉一遍工具，用户不该为这事手动点按钮。
     *
     * 触发条件（任一）：从没成功拉到过工具（toolCount==0）／上次同步超过 [staleMs]。
     * [limit] 限制一次最多连几台，避免拖慢启动或某一步。返回实际同步成功的台数。
     */
    suspend fun autoSyncStale(staleMs: Long = 6 * 60 * 60 * 1000L, limit: Int = 4): Int {
        val now = System.currentTimeMillis()
        val todo = dao.listEnabled()
            .filter { it.toolCount <= 0 || (now - it.lastSyncAt) > staleMs }
            .sortedBy { it.lastSyncAt }
            .take(limit)
        var ok = 0
        todo.forEach { s ->
            val r = runCatching { sync(s.id) }
            if (r.getOrNull() != null) ok++ else {
                // 连不上就记一句状态，别再无限重试刷屏
                runCatching {
                    dao.update(s.copy(statusText = "自动同步失败：" + (r.exceptionOrNull()?.message ?: "未知错误").take(80)))
                }
            }
        }
        return ok
    }

    /**
     * 给系统提示词用的「已安装 MCP 菜单」：名字 + 能干嘛 + 工具数 + 开关状态。
     *
     * 关键点：**关闭的服务器也要列出来**（只花一行 ≈ 25 tokens），
     * 这样 Agent 能自己判断"这次任务用不用得上、要不要开"，不需要用户点名。
     * 绝不能把工具的完整 schema 混进来（那是每轮 260 tokens/个）。
     */
    suspend fun catalog(): List<String> = runCatching {
        val files = store.scan().items.associateBy { it.name }
        dao.listAll().map { s ->
            val file = files[s.name]
            val tools = parseTools(s.toolsJson).map { it.name }
            val names = tools.take(6).joinToString("、")
            val desc = file?.description?.takeIf { it.isNotBlank() }
            // 网关每台服务器至少要让人看见"前几个工具名"，否则模型无法判断该不该启用。
            val summary = when {
                desc != null && names.isNotEmpty() -> desc + "；工具：" + names
                desc != null -> desc
                names.isNotEmpty() -> "工具：" + names
                else -> "（还没同步过工具）"
            }
            val state = if (s.enabled) {
                "已开启"
            } else if (isSessionEnabled(s.name, RunContextHolder.conversationId)) {
                "本会话已启用"
            } else {
                "**已关闭**"
            }
            "- " + s.name + "（" + state + "，工具 " + s.toolCount + " 个）：" + summary
        }
    }.getOrDefault(emptyList())

    /** 当前启用且已同步的服务器所暴露的全部工具。 */
    suspend fun exposedTools(): List<ExposedTool> {
        val enabled = dao.listEnabled()
        val out = ArrayList<ExposedTool>()
        val usedSlugs = HashMap<String, Int>()
        // 先统计 slug 冲突，冲突时追加 id 保证唯一
        enabled.forEach { s ->
            val slug = slugify(s.name)
            usedSlugs[slug] = (usedSlugs[slug] ?: 0) + 1
        }
        enabled.forEach { server ->
            val tools = parseTools(server.toolsJson)
            if (tools.isEmpty()) return@forEach
            val baseSlug = slugify(server.name)
            val serverSlug = if ((usedSlugs[baseSlug] ?: 0) > 1) "${baseSlug}_${server.id}" else baseSlug
            tools.forEach { tool ->
                out.add(
                    ExposedTool(
                        exposedName = "mcp__${serverSlug}__${slugify(tool.name)}",
                        serverId = server.id,
                        serverName = server.name,
                        tool = tool,
                    ),
                )
            }
        }
        return out
    }

    /** 每台启用服务器暴露多少工具、schema 有多大（决定内联还是走网关）。 */
    suspend fun serverSizes(): List<McpExposure.ServerSize> = exposedTools()
        .groupBy { it.serverName }
        .map { (name, tools) ->
            McpExposure.ServerSize(
                name = name,
                toolCount = tools.size,
                schemaChars = tools.sumOf {
                    it.tool.name.length + it.tool.description.length + it.tool.inputSchema.toString().length
                },
            )
        }

    /**
     * 生成给模型的工具定义。
     *
     * **只内联「工具少」的服务器**；工具多的（agg 184 个…）进网关（见 [McpExposure]），
     * 由 mcp_list_tools / mcp_call 两个元工具按需访问 —— 服务器本身仍然一直开着，
     * 只是不再把几百个 schema 塞进每一轮请求。
     */
    suspend fun toolDefs(): List<LlmToolDef> {
        val exposed = exposedTools()
        if (exposed.isEmpty()) return emptyList()
        val inline = McpExposure.plan(serverSizes()).inline.toSet()
        return exposed.filter { it.serverName in inline }.map { item ->
            LlmToolDef(
                name = item.exposedName,
                description = "[MCP·${item.serverName}] ${item.tool.description.ifBlank { item.tool.name }}",
                parametersJson = item.tool.inputSchema,
            )
        }
    }

    /**
     * 网关：某台服务器的工具清单，或某个工具的完整参数结构。
     *
     * 2026-11-10：**关闭的服务器也能查缓存清单**（结果明确标「当前关闭」并给出启用路径），
     * 否则模型在用户没开服务器时连"它有什么工具"都不知道，只能让用户自己去设置里翻。
     */
    suspend fun describeServer(
        nameQuery: String,
        toolName: String? = null,
        conversationId: Long? = null,
    ): String {
        val server = findAnyServer(nameQuery)
            ?: return "没有找到匹配「$nameQuery」的 MCP 服务器。已配置的有：" + serverMenu(conversationId)
        val on = server.enabled || isSessionEnabled(server.name, conversationId)
        val enableHint = if (on) {
            ""
        } else {
            "\n这台服务器当前关闭。要启用：use_tools mcp:${server.name}" +
                "（会先请你确认；只在本会话启用，不修改全局设置）。"
        }
        val tools = parseTools(server.toolsJson)
        if (tools.isEmpty()) {
            return if (on) {
                "「${server.name}」还没有同步到工具列表：请在「设置 → MCP 插件」里点一次同步。"
            } else {
                "「${server.name}」（当前关闭）还没有同步到工具列表。要用它：先在「设置 → MCP 插件」里同步，" +
                    "再 use_tools mcp:${server.name}（会先请你确认）。"
            }
        }
        val wanted = toolName?.trim()?.takeIf { it.isNotBlank() }
        if (wanted != null) {
            val hit = tools.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
                ?: tools.firstOrNull { it.name.contains(wanted, ignoreCase = true) }
                ?: return "「${server.name}」上没有叫「$wanted」的工具。可用：" +
                    tools.take(40).joinToString("、") { it.name }
            return buildString {
                append("工具 ").append(hit.name).append("（").append(server.name)
                if (!on) append("，当前关闭")
                append("）\n")
                if (hit.description.isNotBlank()) append(hit.description).append("\n\n")
                append("参数结构：\n").append(hit.inputSchema.toString().take(4000))
                if (!on) append(enableHint)
            }
        }
        val shown = tools.take(80)
        return buildString {
            append("「").append(server.name).append("」")
            if (!on) append("（当前关闭）")
            append("共 ").append(tools.size).append(" 个工具")
            if (tools.size > shown.size) append("（只列前 ").append(shown.size).append(" 个）")
            append("：\n")
            shown.forEach {
                append("- ").append(it.name).append("：")
                    .append(it.description.replace("\n", " ").take(90)).append('\n')
            }
            append("\n要看某个工具的完整参数结构：mcp_list_tools(server=\"").append(server.name)
                .append("\", tool=\"工具名\")；调用：mcp_call(server=\"").append(server.name)
                .append("\", tool=\"工具名\", arguments={...})")
            append(enableHint)
        }
    }

    /** 网关：按「服务器名 + 工具名」调用（工具名必须是这台服务器上真实存在的）。 */
    suspend fun callByName(
        serverName: String,
        toolName: String,
        argumentsJson: String,
        conversationId: Long? = null,
    ): Pair<Boolean, String> {
        val server = findEnabledServer(serverName, conversationId)
            ?: return true to "没有找到匹配「$serverName」的 MCP 服务器（可能是关闭的；先 use_tools mcp:<名字> 启用，再用 mcp_list_tools 看清单）"
        val known = parseTools(server.toolsJson).firstOrNull { it.name.equals(toolName, ignoreCase = true) }
            ?: return true to "「${server.name}」上没有叫「$toolName」的工具 —— 先用 mcp_list_tools 看清单"
        val result = client.callTool(
            url = server.url,
            headers = parseHeaders(server.headersJson),
            allowPrivate = server.allowPrivate,
            toolName = known.name,
            argumentsJson = argumentsJson,
        )
        return result.fold(
            onSuccess = {
                noteSuccess(server.name)
                it.isError to it.text
            },
            onFailure = { true to mcpFailureText(server, it) },
        )
    }

    /**
     * 失败连击（同一台服务器，进程内 10 分钟窗口）。
     *
     * 为什么不能只靠提示词（实测教训）：规则写了「修不动就停」，但偏弱的模型照样为一个
     * 连不上的本机服务反编译 App 查了两分半钟。**在失败点上给出硬指令**比远处的规则更难忽略——
     * 第二次失败起，工具结果直接升级成「必须现在停：换路或 ask_user」。
     */
    private data class FailureStreak(var count: Int = 0, var lastAt: Long = 0L)

    private val failureStreaks = java.util.concurrent.ConcurrentHashMap<String, FailureStreak>()

    private fun noteFailure(serverName: String): Int {
        val now = System.currentTimeMillis()
        val streak = failureStreaks.getOrPut(serverName) { FailureStreak() }
        synchronized(streak) {
            if (now - streak.lastAt > FAILURE_WINDOW_MS) streak.count = 0
            streak.count += 1
            streak.lastAt = now
            return streak.count
        }
    }

    private fun noteSuccess(serverName: String) {
        failureStreaks.remove(serverName)
    }

    /**
     * MCP 调用失败的**可诊断 + 可收敛**文案。
     *
     * 为什么要做这一层（真实反馈）：模型拿到一句光秃秃的 "Failed to connect to /127.0.0.1:36223"
     * 完全不知道下一步该干嘛——既不查原因也不告诉用户，就直接换路瞎跑。失败文案必须包含
     * 「这是什么、最可能的原因、下一步怎么做、要给用户交代什么」；
     * 连击 ≥2 时还要在**失败点上**强制收口（换路或问用户），防止弱模型一路深挖。
     */
    private fun mcpFailureText(server: McpServerEntity, error: Throwable): String {
        val message = error.message ?: error.javaClass.simpleName
        val streak = noteFailure(server.name)
        val escalation = if (streak >= 2) {
            "❗【「${server.name}」已连续失败 $streak 次】规则要求**现在必须停**：不要再排查修复它" +
                "（不许翻日志 / 翻设置 / 解包 / 搜文件系统），也不要继续试它——立即二选一：" +
                "① 换一条别的路把用户的事办完（除非用户点名要用它）；② 用 ask_user 弹选项问用户" +
                "「继续修它」/「换用别的做法」/「先不做」。\n"
        } else {
            ""
        }
        val host = runCatching { java.net.URI(server.url).host?.lowercase() }.getOrNull()
        val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1"
        val hint = if (isLocal) {
            "提示：它是这台手机上的**本机服务**（由某个 App 提供），连接失败几乎总是那个 App 没在运行" +
                "（被杀了后台 / 没启动 / 端口变了）。处理顺序：" +
                "① 按名字找到提供它的 App（list_apps / pm list packages 搜服务器名或包名）→ 拉起来 → 重试一次（**修复预算到此为止**）；" +
                "② 仍不通就**别往深里挖**（翻日志 / 翻设置页 / 解包分析是越查越贵的方向）：先看这次要干的事有没有别的路（换工具 / 走终端 / 自己写），有就用别的路；" +
                "③ 没有替代、分不清哪条划算、或用户点名要用这个工具 → **用 ask_user 弹选项问用户**（「继续修它」/「换用别的做法」/「先不做」），别一个人闷头往下耗；" +
                "④ **把结论告诉用户**（是哪个 App 没开、你打算怎么办），不要静默换路假装这台服务器不存在。"
        } else {
            "提示：网络或对方服务异常。可以重试一次；仍失败就把「哪台服务器、什么错、试过什么」一并告诉用户，不要静默换路。"
        }
        return escalation + "MCP 调用失败（服务器「${server.name}」${server.url}）：$message\n$hint"
    }

    /** 按名字（精确 → 包含 → 去符号）找一台服务器，**包括当前关闭的**。 */
    suspend fun findAnyServer(query: String): McpServerEntity? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val all = dao.listAll()
        return all.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?: all.firstOrNull { it.name.contains(q, ignoreCase = true) }
            ?: all.firstOrNull { slugify(it.name).contains(slugify(q)) }
    }

    /** 按名字找一台**当前可用**的服务器：全局开启的 + 本会话经确认临时启用的。 */
    private suspend fun findEnabledServer(query: String, conversationId: Long? = null): McpServerEntity? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val usable = dao.listAll().filter { it.enabled || isSessionEnabled(it.name, conversationId) }
        return usable.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?: usable.firstOrNull { it.name.contains(q, ignoreCase = true) }
            ?: usable.firstOrNull { slugify(it.name).contains(slugify(q)) }
    }

    /** 给"没找到"用的服务器菜单：关闭的也列出来（标「关闭」），模型才知道该启用谁。 */
    private suspend fun serverMenu(conversationId: Long? = null): String {
        val all = dao.listAll()
        if (all.isEmpty()) return "（还没有配置 MCP 服务器）"
        return all.joinToString("、") { s ->
            s.name + if (s.enabled || isSessionEnabled(s.name, conversationId)) "" else "（关闭）"
        }
    }

    /** 执行一个暴露的工具。返回 (是否错误, 文本结果)。 */
    suspend fun executeExposed(exposedName: String, argumentsJson: String): Pair<Boolean, String> {
        val exposed = exposedTools().firstOrNull { it.exposedName == exposedName }
            ?: return true to "未知的 MCP 工具：$exposedName（服务器配置可能已变更，请重新同步）"
        val server = dao.getById(exposed.serverId)
            ?: return true to "MCP 服务器已不存在：${exposed.serverName}"
        val result = client.callTool(
            url = server.url,
            headers = parseHeaders(server.headersJson),
            allowPrivate = server.allowPrivate,
            toolName = exposed.tool.name,
            argumentsJson = argumentsJson,
        )
        return result.fold(
            onSuccess = {
                noteSuccess(server.name)
                it.isError to it.text
            },
            onFailure = { true to mcpFailureText(server, it) },
        )
    }

    fun parseTools(toolsJson: String?): List<McpToolDef> {
        if (toolsJson.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(toolListSerializer, toolsJson) }.getOrDefault(emptyList())
    }

    fun parseHeaders(headersJson: String?): Map<String, String> {
        if (headersJson.isNullOrBlank()) return emptyMap()
        return try {
            val obj = json.parseToJsonElement(headersJson) as? JsonObject ?: return emptyMap()
            obj.entries.mapNotNull { (key, value) ->
                val text = (value as? JsonPrimitive)?.content ?: return@mapNotNull null
                key to text
            }.toMap()
        } catch (t: Throwable) {
            emptyMap()
        }
    }

    fun validateHeaders(headersJson: String?) {
        if (headersJson.isNullOrBlank()) return
        val obj = try {
            json.parseToJsonElement(headersJson) as? JsonObject
        } catch (t: Throwable) {
            null
        } ?: throw IllegalArgumentException("请求头必须是 JSON 对象，例如 {\"Authorization\":\"Bearer xxx\"}")
        obj.entries.forEach { (key, value) ->
            if (key.isBlank()) throw IllegalArgumentException("请求头名称不能为空")
            if (value !is JsonPrimitive || !value.isString) {
                throw IllegalArgumentException("请求头 $key 的值必须是字符串")
            }
        }
    }

    /**
     * 2026-10-28 放松 URL 风控后唯一保留的"防呆"：MCP 地址必须是 http/https
     * （不是安全边界，只是避免把 "abc" 存成配置后连接时报一句难懂的错）。
     */
    private fun requireHttpUrl(url: String) {
        val u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            throw IllegalArgumentException("MCP 地址需要以 http:// 或 https:// 开头：$u")
        }
    }

    private fun slugify(raw: String): String {
        val cleaned = raw.lowercase()
            .map { if (it.isLetterOrDigit()) it else '_' }
            .joinToString("")
            .trim('_')
            .replace(Regex("_+"), "_")
        return cleaned.ifBlank { "srv" }.take(24)
    }
}
